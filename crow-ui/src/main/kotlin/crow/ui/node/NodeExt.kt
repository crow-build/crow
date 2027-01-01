package crow.ui.node

/**
 * Cold per-node state hub, allocated lazily on first use.
 *
 * Instead of a single ~760-byte monolith allocated whenever a node sets any cold property (such as
 * `contentDescription`, `onClick`, `spacing`, rounded corners, or a `RenderNode` layer), state is
 * partitioned into small focused sub-extensions allocated independently on first write. All
 * existing property names stay directly on [NodeExt] so callers remain unchanged.
 */
internal class NodeExt {
    internal var layout: NodeLayoutExt? = null
    internal var visual: NodeVisualExt? = null
    internal var layerExt: NodeLayerExt? = null
    internal var input: NodeInputExt? = null
    internal var semantics: NodeSemanticsExt? = null
    internal var misc: NodeMiscExt? = null

    /**
     * Explicit layout direction when [LNode.F_DIR_EXPLICIT] is set (`true` = RTL, `false` = LTR).
     * Packed alongside [roleByte], [checkedByte], and [expandedByte] in the hub's 4-byte alignment
     * slot so clickable, checkable, and expandable controls avoid allocating [NodeSemanticsExt].
     */
    var explicitRtl: Boolean = false
    private var roleByte: Byte = LNode.ROLE_NONE.toByte()
    private var checkedByte: Byte = LNode.NOT_CHECKABLE.toByte()
    private var expandedByte: Byte = LNode.NOT_EXPANDABLE.toByte()

    private fun layout(): NodeLayoutExt =
        layout
            ?: NodeLayoutExt().also {
                layout = it
                activeMountProbe?.onNodeSubExtAllocated("Layout")
            }

    private fun layoutExtra(): NodeLayoutExtra {
        val l = layout()
        return l.extra
            ?: NodeLayoutExtra().also {
                l.extra = it
                activeMountProbe?.onNodeSubExtAllocated("LayoutExtra")
            }
    }

    private fun visual(): NodeVisualExt =
        visual
            ?: NodeVisualExt().also {
                visual = it
                activeMountProbe?.onNodeSubExtAllocated("Visual")
            }

    private fun visualExtra(): NodeVisualExtra {
        val v = visual()
        return v.extra
            ?: NodeVisualExtra().also {
                v.extra = it
                activeMountProbe?.onNodeSubExtAllocated("VisualExtra")
            }
    }

    private fun layerExt(): NodeLayerExt =
        layerExt
            ?: NodeLayerExt().also {
                layerExt = it
                activeMountProbe?.onNodeSubExtAllocated("Layer")
            }

    private fun layerExtra(): NodeLayerExtra {
        val le = layerExt()
        return le.extra
            ?: NodeLayerExtra().also {
                le.extra = it
                activeMountProbe?.onNodeSubExtAllocated("LayerExtra")
            }
    }

    private fun input(): NodeInputExt =
        input
            ?: NodeInputExt().also {
                input = it
                activeMountProbe?.onNodeSubExtAllocated("Input")
            }

    private fun inputExtra(): NodeInputExtra {
        val i = input()
        return i.extra
            ?: NodeInputExtra().also {
                i.extra = it
                activeMountProbe?.onNodeSubExtAllocated("InputExtra")
            }
    }

    private fun semantics(): NodeSemanticsExt =
        semantics
            ?: NodeSemanticsExt().also {
                semantics = it
                activeMountProbe?.onNodeSubExtAllocated("Semantics")
            }

    private fun semanticsExtra(): NodeSemanticsExtra {
        val s = semantics()
        return s.extra
            ?: NodeSemanticsExtra().also {
                s.extra = it
                activeMountProbe?.onNodeSubExtAllocated("SemanticsExtra")
            }
    }

    private fun misc(): NodeMiscExt =
        misc
            ?: NodeMiscExt().also {
                misc = it
                activeMountProbe?.onNodeSubExtAllocated("Misc")
            }

    private fun scroll(): NodeScrollExt {
        val m = misc()
        return m.scroll
            ?: NodeScrollExt().also {
                m.scroll = it
                activeMountProbe?.onNodeSubExtAllocated("Scroll")
            }
    }

    private fun callbacks(): NodeCallbacksExt {
        val m = misc()
        return m.callbacks
            ?: NodeCallbacksExt().also {
                m.callbacks = it
                activeMountProbe?.onNodeSubExtAllocated("Callbacks")
            }
    }

    // --- Misc (host, owner) -----------------------------------------------------------------

    var host: PlatformHost?
        get() = misc?.host
        set(value) {
            if (value == null && misc == null) return
            misc().host = value
        }

    var nodeOwner: crow.signals.Owner?
        get() = misc?.nodeOwner
        set(value) {
            if (value == null && misc == null) return
            misc().nodeOwner = value
        }

    // --- Input (clicks, drags, press/hover/focus/key, indication, roving, transform) --------

    var handlerOwner: crow.signals.Owner?
        get() = input?.handlerOwner
        set(value) {
            if (value == null && input == null) return
            input().handlerOwner = value
        }

    var clickOwner: crow.signals.Owner?
        get() = input?.clickOwner
        set(value) {
            if (value == null && input == null) return
            input().clickOwner = value
        }

    var onClick: (() -> Unit)?
        get() = input?.onClick
        set(value) {
            if (value == null && input == null) return
            input().onClick = value
        }

    var clickLabel: String?
        get() = input?.extra?.clickLabel
        set(value) {
            if (value == null && input?.extra == null) return
            inputExtra().clickLabel = value
        }

    var onLongClick: (() -> Unit)?
        get() = input?.extra?.onLongClick
        set(value) {
            if (value == null && input?.extra == null) return
            inputExtra().onLongClick = value
        }

    var longClickLabel: String?
        get() = input?.extra?.longClickLabel
        set(value) {
            if (value == null && input?.extra == null) return
            inputExtra().longClickLabel = value
        }

    var onDoubleClick: (() -> Unit)?
        get() = input?.extra?.onDoubleClick
        set(value) {
            if (value == null && input?.extra == null) return
            inputExtra().onDoubleClick = value
        }

    var doubleClickLabel: String?
        get() = input?.extra?.doubleClickLabel
        set(value) {
            if (value == null && input?.extra == null) return
            inputExtra().doubleClickLabel = value
        }

    var touchLongClick: Boolean
        get() = input?.extra?.touchLongClick ?: false
        set(value) {
            if (!value && input?.extra == null) return
            inputExtra().touchLongClick = value
        }

    var textSelection: TextSelectionController?
        get() = input?.extra?.textSelection
        set(value) {
            if (value == null && input?.extra == null) return
            inputExtra().textSelection = value
        }

    var selectionDisabled: Boolean
        get() = input?.extra?.selectionDisabled ?: false
        set(value) {
            if (!value && input?.extra == null) return
            inputExtra().selectionDisabled = value
        }

    var hapticOnLongClick: Boolean
        get() = input?.extra?.hapticOnLongClick ?: true
        set(value) {
            if (value && input?.extra == null) return
            inputExtra().hapticOnLongClick = value
        }

    var horizontalDrag: DragHandler?
        get() = input?.extra?.horizontalDrag
        set(value) {
            if (value == null && input?.extra == null) return
            inputExtra().horizontalDrag = value
        }

    var verticalDrag: DragHandler?
        get() = input?.extra?.verticalDrag
        set(value) {
            if (value == null && input?.extra == null) return
            inputExtra().verticalDrag = value
        }

    var drag2D: Drag2DHandler?
        get() = input?.extra?.drag2D
        set(value) {
            if (value == null && input?.extra == null) return
            inputExtra().drag2D = value
        }

    var interaction: crow.style.Interaction?
        get() = input?.interaction
        set(value) {
            if (value == null && input == null) return
            input().interaction = value
        }

    var feedsInteraction: Boolean
        get() = input?.feedsInteraction ?: false
        set(value) {
            if (!value && input == null) return
            input().feedsInteraction = value
        }

    var rovingGroup: RovingGroupDelegate?
        get() = input?.extra?.rovingGroup
        set(value) {
            if (value == null && input?.extra == null) return
            inputExtra().rovingGroup = value
        }

    var rovingContainer: RovingGroupDelegate?
        get() = input?.extra?.rovingContainer
        set(value) {
            if (value == null && input?.extra == null) return
            inputExtra().rovingContainer = value
        }

    var onPressedChanged: ((Boolean) -> Unit)?
        get() = input?.onPressedChanged
        set(value) {
            if (value == null && input == null) return
            input().onPressedChanged = value
        }

    var extraPressedChanged: ArrayList<(Boolean) -> Unit>?
        get() = input?.extra?.extraPressedChanged
        set(value) {
            if (value == null && input?.extra == null) return
            inputExtra().extraPressedChanged = value
        }

    var onHoveredChanged: ArrayList<(Boolean) -> Unit>?
        get() = input?.extra?.onHoveredChanged
        set(value) {
            if (value == null && input?.extra == null) return
            inputExtra().onHoveredChanged = value
        }

    var onFocusChanged: ArrayList<(Boolean, Boolean) -> Unit>?
        get() = input?.extra?.onFocusChanged
        set(value) {
            if (value == null && input?.extra == null) return
            inputExtra().onFocusChanged = value
        }

    var onKeyEvent: ArrayList<(crow.ui.PlatformKeyEvent) -> Boolean>?
        get() = input?.extra?.onKeyEvent
        set(value) {
            if (value == null && input?.extra == null) return
            inputExtra().onKeyEvent = value
        }

    var indication: crow.ui.Indication?
        get() = input?.extra?.indication
        set(value) {
            if (value == null && input?.extra == null) return
            inputExtra().indication = value
        }

    var indicationOwner: crow.signals.Owner?
        get() = input?.extra?.indicationOwner
        set(value) {
            if (value == null && input?.extra == null) return
            inputExtra().indicationOwner = value
        }

    var interactionState: crow.ui.InteractionState?
        get() = input?.extra?.interactionState
        set(value) {
            if (value == null && input?.extra == null) return
            inputExtra().interactionState = value
        }

    var indicationStage: Int
        get() = input?.extra?.indicationStage ?: -1
        set(value) {
            if (value == -1 && input?.extra == null) return
            inputExtra().indicationStage = value
        }

    var clickStage: Int
        get() = input?.clickStage?.toInt() ?: -1
        set(value) {
            if (value == -1 && input == null) return
            input().clickStage = value.toShort()
        }

    var hitFilter: ((Int, Int) -> Boolean)?
        get() = input?.extra?.hitFilter
        set(value) {
            if (value == null && input?.extra == null) return
            inputExtra().hitFilter = value
        }

    var lastPointerLocalX: Float
        get() = input?.extra?.lastPointerLocalX ?: Float.NaN
        set(value) {
            if (value.isNaN() && input?.extra == null) return
            inputExtra().lastPointerLocalX = value
        }

    var lastPointerLocalY: Float
        get() = input?.extra?.lastPointerLocalY ?: Float.NaN
        set(value) {
            if (value.isNaN() && input?.extra == null) return
            inputExtra().lastPointerLocalY = value
        }

    var transformHandler: TransformHandler?
        get() = input?.extra?.transformHandler
        set(value) {
            if (value == null && input?.extra == null) return
            inputExtra().transformHandler = value
        }

    // --- Semantics & Accessibility ----------------------------------------------------------

    var contentDescription: String?
        get() = semantics?.contentDescription
        set(value) {
            if (value == null && semantics == null) return
            semantics().contentDescription = value
        }

    var stateDescription: String?
        get() = semantics?.extra?.stateDescription
        set(value) {
            if (value == null && semantics?.extra == null) return
            semanticsExtra().stateDescription = value
        }

    var liveRegion: Int
        get() = semantics?.extra?.liveRegion ?: 0
        set(value) {
            if (value == 0 && semantics?.extra == null) return
            semanticsExtra().liveRegion = value
        }

    var semanticsHidden: Boolean
        get() = semantics?.hasFlag(SEM_HIDDEN) ?: false
        set(value) {
            if (!value && semantics == null) return
            semantics().setFlag(SEM_HIDDEN, value)
        }

    var minTouchTargetPx: Int
        get() = semantics?.minTouchTargetPx ?: 0
        set(value) {
            if (value == 0 && semantics == null) return
            semantics().minTouchTargetPx = value
        }

    var subtreeTouchExpansion: Boolean
        get() = semantics?.hasFlag(SEM_SUBTREE_TOUCH) ?: false
        set(value) {
            if (!value && semantics == null) return
            semantics().setFlag(SEM_SUBTREE_TOUCH, value)
        }

    var accessibilityId: Int
        get() = semantics?.accessibilityId ?: 0
        set(value) {
            if (value == 0 && semantics == null) return
            semantics().accessibilityId = value
        }

    var role: Int
        get() = roleByte.toInt()
        set(value) {
            roleByte = value.toByte()
        }

    var checked: Int
        get() = checkedByte.toInt()
        set(value) {
            checkedByte = value.toByte()
        }

    var selected: Boolean
        get() = semantics?.hasFlag(SEM_SELECTED) ?: false
        set(value) {
            if (!value && semantics == null) return
            semantics().setFlag(SEM_SELECTED, value)
        }

    var rangeInfo: FloatArray?
        get() = semantics?.extra?.rangeInfo
        set(value) {
            if (value == null && semantics?.extra == null) return
            semanticsExtra().rangeInfo = value
        }

    var rangeStep: Float
        get() = semantics?.extra?.rangeStep ?: 0f
        set(value) {
            if (value == 0f && semantics?.extra == null) return
            semanticsExtra().rangeStep = value
        }

    var rangeSetValue: ((Float) -> Unit)?
        get() = semantics?.extra?.rangeSetValue
        set(value) {
            if (value == null && semantics?.extra == null) return
            semanticsExtra().rangeSetValue = value
        }

    var rangeBoundsInfo: FloatArray?
        get() = semantics?.extra?.rangeBoundsInfo
        set(value) {
            if (value == null && semantics?.extra == null) return
            semanticsExtra().rangeBoundsInfo = value
        }

    var rangeBoundsStep: Float
        get() = semantics?.extra?.rangeBoundsStep ?: 0f
        set(value) {
            if (value == 0f && semantics?.extra == null) return
            semanticsExtra().rangeBoundsStep = value
        }

    var rangeSetBounds: ((Float, Float) -> Unit)?
        get() = semantics?.extra?.rangeSetBounds
        set(value) {
            if (value == null && semantics?.extra == null) return
            semanticsExtra().rangeSetBounds = value
        }

    var expanded: Int
        get() = expandedByte.toInt()
        set(value) {
            expandedByte = value.toByte()
        }

    var hasPopup: Boolean
        get() = semantics?.hasFlag(SEM_HAS_POPUP) ?: false
        set(value) {
            if (!value && semantics == null) return
            semantics().setFlag(SEM_HAS_POPUP, value)
        }

    var opensMenu: Boolean
        get() = semantics?.hasFlag(SEM_OPENS_MENU) ?: false
        set(value) {
            if (!value && semantics == null) return
            semantics().setFlag(SEM_OPENS_MENU, value)
        }

    var fieldLabel: String?
        get() = semantics?.extra?.fieldLabel
        set(value) {
            if (value == null && semantics?.extra == null) return
            semanticsExtra().fieldLabel = value
        }

    var errorMessage: String?
        get() = semantics?.extra?.errorMessage
        set(value) {
            if (value == null && semantics?.extra == null) return
            semanticsExtra().errorMessage = value
        }

    var labelAnchor: crow.ui.AnchorRef?
        get() = semantics?.extra?.labelAnchor
        set(value) {
            if (value == null && semantics?.extra == null) return
            semanticsExtra().labelAnchor = value
        }

    var errorAnchor: crow.ui.AnchorRef?
        get() = semantics?.extra?.errorAnchor
        set(value) {
            if (value == null && semantics?.extra == null) return
            semanticsExtra().errorAnchor = value
        }

    var errorAnchorActive: Boolean
        get() = semantics?.hasFlag(SEM_ERROR_ANCHOR_ACTIVE) ?: false
        set(value) {
            if (!value && semantics == null) return
            semantics().setFlag(SEM_ERROR_ANCHOR_ACTIVE, value)
        }

    var agentConfirmReason: String?
        get() = semantics?.extra?.agentConfirmReason
        set(value) {
            if (value == null && semantics?.extra == null) return
            semanticsExtra().agentConfirmReason = value
        }

    var agentSecret: Boolean
        get() = semantics?.hasFlag(SEM_AGENT_SECRET) ?: false
        set(value) {
            if (!value && semantics == null) return
            semantics().setFlag(SEM_AGENT_SECRET, value)
        }

    var agentHidden: Boolean
        get() = semantics?.hasFlag(SEM_AGENT_HIDDEN) ?: false
        set(value) {
            if (!value && semantics == null) return
            semantics().setFlag(SEM_AGENT_HIDDEN, value)
        }

    var pagerCount: Int
        get() = semantics?.extra?.pagerCount ?: -1
        set(value) {
            if (value == -1 && semantics?.extra == null) return
            semanticsExtra().pagerCount = value
        }

    var pagerCurrentPage: Int
        get() = semantics?.extra?.pagerCurrentPage ?: 0
        set(value) {
            if (value == 0 && semantics?.extra == null) return
            semanticsExtra().pagerCurrentPage = value
        }

    var pagerLabelProvider: ((Int) -> String)?
        get() = semantics?.extra?.pagerLabelProvider
        set(value) {
            if (value == null && semantics?.extra == null) return
            semanticsExtra().pagerLabelProvider = value
        }

    var pagerSelectPage: ((Int) -> Boolean)?
        get() = semantics?.extra?.pagerSelectPage
        set(value) {
            if (value == null && semantics?.extra == null) return
            semanticsExtra().pagerSelectPage = value
        }

    var semanticsActions: ArrayList<SemanticsAction>?
        get() = semantics?.extra?.semanticsActions
        set(value) {
            if (value == null && semantics?.extra == null) return
            semanticsExtra().semanticsActions = value
        }

    // --- Scroll -----------------------------------------------------------------------------

    var scrollY: Int
        get() = misc?.scroll?.scrollY ?: 0
        set(value) {
            if (value == 0 && misc?.scroll == null) return
            scroll().scrollY = value
        }

    var maxScrollY: Int
        get() = misc?.scroll?.maxScrollY ?: 0
        set(value) {
            if (value == 0 && misc?.scroll == null) return
            scroll().maxScrollY = value
        }

    var scrollX: Int
        get() = misc?.scroll?.scrollX ?: 0
        set(value) {
            if (value == 0 && misc?.scroll == null) return
            scroll().scrollX = value
        }

    var maxScrollX: Int
        get() = misc?.scroll?.maxScrollX ?: 0
        set(value) {
            if (value == 0 && misc?.scroll == null) return
            scroll().maxScrollX = value
        }

    var onScrollChange: ((value: Int, maxValue: Int) -> Unit)?
        get() = misc?.scroll?.onScrollChange
        set(value) {
            if (value == null && misc?.scroll == null) return
            scroll().onScrollChange = value
        }

    var onScrollTouchInterrupt: (() -> Boolean)?
        get() = misc?.scroll?.onScrollTouchInterrupt
        set(value) {
            if (value == null && misc?.scroll == null) return
            scroll().onScrollTouchInterrupt = value
        }

    var overscroll: PlatformOverscroll?
        get() = misc?.scroll?.overscroll
        set(value) {
            if (value == null && misc?.scroll == null) return
            scroll().overscroll = value
        }

    var nestedScrollConnections: ArrayList<crow.ui.NestedScrollConnection>?
        get() = misc?.scroll?.nestedScrollConnections
        set(value) {
            if (value == null && misc?.scroll == null) return
            scroll().nestedScrollConnections = value
        }

    // --- Layers, chunks, graphicsLayer props ------------------------------------------------

    var contentChanges: Int
        get() = layerExt?.contentChanges ?: 0
        set(value) {
            if (value == 0 && layerExt == null) return
            layerExt().contentChanges = value
        }

    var layer: PlatformRenderLayer?
        get() = layerExt?.layer
        set(value) {
            if (value == null && layerExt == null) return
            layerExt().layer = value
        }

    /** How far this node's layer draws (see [DrawReach]); null before its first recording. */
    var layerReach: LayerReach?
        get() = layerExt?.reach
        set(value) {
            if (value == null && layerExt == null) return
            layerExt().reach = value
        }

    var replayLayer: PlatformRenderLayer?
        get() = layerExt?.extra?.replayLayer
        set(value) {
            if (value == null && layerExt?.extra == null) return
            layerExtra().replayLayer = value
        }

    var replayGeneration: Long
        get() = layerExt?.extra?.replayGeneration ?: -1L
        set(value) {
            if (value == -1L && layerExt?.extra == null) return
            layerExtra().replayGeneration = value
        }

    var chunks: Array<PlatformRenderLayer?>?
        get() = layerExt?.extra?.chunks
        set(value) {
            if (value == null && layerExt?.extra == null) return
            layerExtra().chunks = value
        }

    var chunkDirty: BooleanArray?
        get() = layerExt?.extra?.chunkDirty
        set(value) {
            if (value == null && layerExt?.extra == null) return
            layerExtra().chunkDirty = value
        }

    var chunkWidth: Int
        get() = layerExt?.extra?.chunkWidth ?: -1
        set(value) {
            if (value == -1 && layerExt?.extra == null) return
            layerExtra().chunkWidth = value
        }

    var chunksStale: Boolean
        get() = layerExt?.extra?.chunksStale ?: true
        set(value) {
            if (value && layerExt?.extra == null) return
            layerExtra().chunksStale = value
        }

    var hasLayerProps: Boolean
        get() = layerExt?.extra?.hasLayerProps ?: false
        set(value) {
            if (!value && layerExt?.extra == null) return
            layerExtra().hasLayerProps = value
        }

    var layerAlpha: Float
        get() = layerExt?.extra?.layerAlpha ?: 1f
        set(value) {
            if (value == 1f && layerExt?.extra == null) return
            layerExtra().layerAlpha = value
        }

    var layerTx: Float
        get() = layerExt?.extra?.layerTx ?: 0f
        set(value) {
            if (value == 0f && layerExt?.extra == null) return
            layerExtra().layerTx = value
        }

    var layerTy: Float
        get() = layerExt?.extra?.layerTy ?: 0f
        set(value) {
            if (value == 0f && layerExt?.extra == null) return
            layerExtra().layerTy = value
        }

    var layerScaleX: Float
        get() = layerExt?.extra?.layerScaleX ?: 1f
        set(value) {
            if (value == 1f && layerExt?.extra == null) return
            layerExtra().layerScaleX = value
        }

    var layerScaleY: Float
        get() = layerExt?.extra?.layerScaleY ?: 1f
        set(value) {
            if (value == 1f && layerExt?.extra == null) return
            layerExtra().layerScaleY = value
        }

    var layerRotation: Float
        get() = layerExt?.extra?.layerRotation ?: 0f
        set(value) {
            if (value == 0f && layerExt?.extra == null) return
            layerExtra().layerRotation = value
        }

    var layerRotationX: Float
        get() = layerExt?.extra?.layerRotationX ?: 0f
        set(value) {
            if (value == 0f && layerExt?.extra == null) return
            layerExtra().layerRotationX = value
        }

    var layerRotationY: Float
        get() = layerExt?.extra?.layerRotationY ?: 0f
        set(value) {
            if (value == 0f && layerExt?.extra == null) return
            layerExtra().layerRotationY = value
        }

    var layerCameraDistance: Float
        get() = layerExt?.extra?.layerCameraDistance ?: 8f
        set(value) {
            if (value == 8f && layerExt?.extra == null) return
            layerExtra().layerCameraDistance = value
        }

    var layerPivotX: Float
        get() = layerExt?.extra?.layerPivotX ?: 0.5f
        set(value) {
            if (value == 0.5f && layerExt?.extra == null) return
            layerExtra().layerPivotX = value
        }

    var layerPivotY: Float
        get() = layerExt?.extra?.layerPivotY ?: 0.5f
        set(value) {
            if (value == 0.5f && layerExt?.extra == null) return
            layerExtra().layerPivotY = value
        }

    var layerCornerTopStart: Float
        get() = layerExt?.extra?.layerCornerTopStart ?: 0f
        set(value) {
            if (value == 0f && layerExt?.extra == null) return
            layerExtra().layerCornerTopStart = value
        }

    var layerCornerTopEnd: Float
        get() = layerExt?.extra?.layerCornerTopEnd ?: 0f
        set(value) {
            if (value == 0f && layerExt?.extra == null) return
            layerExtra().layerCornerTopEnd = value
        }

    var layerCornerBottomEnd: Float
        get() = layerExt?.extra?.layerCornerBottomEnd ?: 0f
        set(value) {
            if (value == 0f && layerExt?.extra == null) return
            layerExtra().layerCornerBottomEnd = value
        }

    var layerCornerBottomStart: Float
        get() = layerExt?.extra?.layerCornerBottomStart ?: 0f
        set(value) {
            if (value == 0f && layerExt?.extra == null) return
            layerExtra().layerCornerBottomStart = value
        }

    var layerScrimAlpha: Float
        get() = layerExt?.extra?.layerScrimAlpha ?: 0f
        set(value) {
            if (value == 0f && layerExt?.extra == null) return
            layerExtra().layerScrimAlpha = value
        }

    var layerScrimColor: Int
        get() = layerExt?.extra?.layerScrimColor ?: 0xFF000000.toInt()
        set(value) {
            if (value == 0xFF000000.toInt() && layerExt?.extra == null) return
            layerExtra().layerScrimColor = value
        }

    var layerShadowElevation: Float
        get() = layerExt?.extra?.layerShadowElevation ?: 0f
        set(value) {
            if (value == 0f && layerExt?.extra == null) return
            layerExtra().layerShadowElevation = value
        }

    var layerEdgeShadowAlpha: Float
        get() = layerExt?.extra?.layerEdgeShadowAlpha ?: 0f
        set(value) {
            if (value == 0f && layerExt?.extra == null) return
            layerExtra().layerEdgeShadowAlpha = value
        }

    var layerZIndex: Float
        get() = layerExt?.extra?.layerZIndex ?: 0f
        set(value) {
            if (value == 0f && layerExt?.extra == null) return
            layerExtra().layerZIndex = value
        }

    var layerOffscreen: Boolean
        get() = layerExt?.extra?.layerOffscreen ?: false
        set(value) {
            if (!value && layerExt?.extra == null) return
            layerExtra().layerOffscreen = value
        }

    var boundsTx: Float
        get() = layerExt?.extra?.boundsTx ?: 0f
        set(value) {
            if (value == 0f && layerExt?.extra == null) return
            layerExtra().boundsTx = value
        }

    var boundsTy: Float
        get() = layerExt?.extra?.boundsTy ?: 0f
        set(value) {
            if (value == 0f && layerExt?.extra == null) return
            layerExtra().boundsTy = value
        }

    var layerBlurRadiusPx: Float
        get() = layerExt?.extra?.layerBlurRadiusPx ?: 0f
        set(value) {
            if (value == 0f && layerExt?.extra == null) return
            layerExtra().layerBlurRadiusPx = value
        }

    var cachedBlurRadiusPx: Float
        get() = layerExt?.extra?.cachedBlurRadiusPx ?: 0f
        set(value) {
            if (value == 0f && layerExt?.extra == null) return
            layerExtra().cachedBlurRadiusPx = value
        }

    var cachedBlurEffect: Any?
        get() = layerExt?.extra?.cachedBlurEffect
        set(value) {
            if (value == null && layerExt?.extra == null) return
            layerExtra().cachedBlurEffect = value
        }

    var layerRenderEffect: Any?
        get() = layerExt?.extra?.layerRenderEffect
        set(value) {
            if (value == null && layerExt?.extra == null) return
            layerExtra().layerRenderEffect = value
        }

    val hasLayerCorners: Boolean
        get() {
            val le = layerExt?.extra ?: return false
            return le.layerCornerTopStart > 0f ||
                le.layerCornerTopEnd > 0f ||
                le.layerCornerBottomEnd > 0f ||
                le.layerCornerBottomStart > 0f
        }

    var placeDx: Int
        get() = layerExt?.extra?.placeDx ?: 0
        set(value) {
            if (value == 0 && layerExt?.extra == null) return
            layerExtra().placeDx = value
        }

    var placeDy: Int
        get() = layerExt?.extra?.placeDy ?: 0
        set(value) {
            if (value == 0 && layerExt?.extra == null) return
            layerExtra().placeDy = value
        }

    var hasLayerClip: Boolean
        get() = layerExt?.extra?.hasLayerClip ?: false
        set(value) {
            if (!value && layerExt?.extra == null) return
            layerExtra().hasLayerClip = value
        }

    var layerClipLeft: Int
        get() = layerExt?.extra?.layerClipLeft ?: 0
        set(value) {
            if (value == 0 && layerExt?.extra == null) return
            layerExtra().layerClipLeft = value
        }

    var layerClipTop: Int
        get() = layerExt?.extra?.layerClipTop ?: 0
        set(value) {
            if (value == 0 && layerExt?.extra == null) return
            layerExtra().layerClipTop = value
        }

    var layerClipRight: Int
        get() = layerExt?.extra?.layerClipRight ?: 0
        set(value) {
            if (value == 0 && layerExt?.extra == null) return
            layerExtra().layerClipRight = value
        }

    var layerClipBottom: Int
        get() = layerExt?.extra?.layerClipBottom ?: 0
        set(value) {
            if (value == 0 && layerExt?.extra == null) return
            layerExtra().layerClipBottom = value
        }

    var layerClipRadius: Float
        get() = layerExt?.extra?.layerClipRadius ?: 0f
        set(value) {
            if (value == 0f && layerExt?.extra == null) return
            layerExtra().layerClipRadius = value
        }

    /** See [LNode.isConcealed]. */
    var concealed: Boolean
        get() = layerExt?.extra?.concealed ?: false
        set(value) {
            if (!value && layerExt?.extra == null) return
            layerExtra().concealed = value
        }

    // --- Layout (margins, arrangement, spacing, child align, layoutChain, intrinsics) -------

    var marginLeft: Int
        get() = layout?.marginLeft ?: 0
        set(value) {
            if (value == 0 && layout == null) return
            layout().marginLeft = value
        }

    var marginTop: Int
        get() = layout?.marginTop ?: 0
        set(value) {
            if (value == 0 && layout == null) return
            layout().marginTop = value
        }

    var marginRight: Int
        get() = layout?.marginRight ?: 0
        set(value) {
            if (value == 0 && layout == null) return
            layout().marginRight = value
        }

    var marginBottom: Int
        get() = layout?.marginBottom ?: 0
        set(value) {
            if (value == 0 && layout == null) return
            layout().marginBottom = value
        }

    var dirtyChildren: ArrayList<LNode>?
        get() = layout?.dirtyChildren
        set(value) {
            if (value == null && layout == null) return
            layout().dirtyChildren = value
        }

    var widthFraction: Float
        get() = layout?.widthFraction ?: 1f
        set(value) {
            if (value == 1f && layout == null) return
            layout().widthFraction = value
        }

    var arrangement: Int
        get() = layout?.arrangement?.toInt() ?: LNode.ARRANGE_START
        set(value) {
            if (value == LNode.ARRANGE_START && layout == null) return
            layout().arrangement = value.toByte()
        }

    var spacing: Int
        get() = layout?.spacing ?: 0
        set(value) {
            if (value == 0 && layout == null) return
            layout().spacing = value
        }

    var childAlignBox: Int
        get() = layout?.childAlignBox?.toInt() ?: LNode.ALIGN_UNSET
        set(value) {
            if (value == LNode.ALIGN_UNSET && layout == null) return
            layout().childAlignBox = value.toByte()
        }

    var childAlignVertical: Int
        get() = layout?.childAlignVertical?.toInt() ?: LNode.ALIGN_UNSET
        set(value) {
            if (value == LNode.ALIGN_UNSET && layout == null) return
            layout().childAlignVertical = value.toByte()
        }

    var childAlignHorizontal: Int
        get() = layout?.childAlignHorizontal?.toInt() ?: LNode.ALIGN_UNSET
        set(value) {
            if (value == LNode.ALIGN_UNSET && layout == null) return
            layout().childAlignHorizontal = value.toByte()
        }

    var dynamicPaddings: ArrayList<DynamicPadding>?
        get() = layout?.extra?.dynamicPaddings
        set(value) {
            if (value == null && layout?.extra == null) return
            layoutExtra().dynamicPaddings = value
        }

    var paddedInsets: Int
        get() = layout?.extra?.paddedInsets ?: 0
        set(value) {
            if (value == 0 && layout?.extra == null) return
            layoutExtra().paddedInsets = value
        }

    var measureHooks: ArrayList<() -> Unit>?
        get() = layout?.extra?.measureHooks
        set(value) {
            if (value == null && layout?.extra == null) return
            layoutExtra().measureHooks = value
        }

    var layoutChain: ArrayList<LayoutOp>?
        get() = layout?.extra?.layoutChain
        set(value) {
            if (value == null && layout?.extra == null) return
            layoutExtra().layoutChain = value
        }

    var stageConstraints: IntArray?
        get() = layout?.extra?.stageConstraints
        set(value) {
            if (value == null && layout?.extra == null) return
            layoutExtra().stageConstraints = value
        }

    var stageBounds: IntArray?
        get() = layout?.extra?.stageBounds
        set(value) {
            if (value == null && layout?.extra == null) return
            layoutExtra().stageBounds = value
        }

    var chainMinX: Int
        get() = layout?.extra?.chainMinX ?: 0
        set(value) {
            if (value == 0 && layout?.extra == null) return
            layoutExtra().chainMinX = value
        }

    var chainMinY: Int
        get() = layout?.extra?.chainMinY ?: 0
        set(value) {
            if (value == 0 && layout?.extra == null) return
            layoutExtra().chainMinY = value
        }

    var chainMaxX: Int
        get() = layout?.extra?.chainMaxX ?: 0
        set(value) {
            if (value == 0 && layout?.extra == null) return
            layoutExtra().chainMaxX = value
        }

    var chainMaxY: Int
        get() = layout?.extra?.chainMaxY ?: 0
        set(value) {
            if (value == 0 && layout?.extra == null) return
            layoutExtra().chainMaxY = value
        }

    var lastInnerMaxW: Int
        get() = layout?.extra?.lastInnerMaxW ?: 0
        set(value) {
            if (value == 0 && layout?.extra == null) return
            layoutExtra().lastInnerMaxW = value
        }

    var intrinsicCache: IntArray?
        get() = layout?.extra?.intrinsicCache
        set(value) {
            if (value == null && layout?.extra == null) return
            layoutExtra().intrinsicCache = value
        }

    var unplaced: Boolean
        get() = layout?.extra?.unplaced ?: false
        set(value) {
            if (!value && layout?.extra == null) return
            layoutExtra().unplaced = value
        }

    var layoutId: Any?
        get() = layout?.extra?.layoutId
        set(value) {
            if (value == null && layout?.extra == null) return
            layoutExtra().layoutId = value
        }

    var customPlaceable: Any?
        get() = layout?.extra?.customPlaceable
        set(value) {
            if (value == null && layout?.extra == null) return
            layoutExtra().customPlaceable = value
        }

    // --- Visual (corners, elevation, overlay, gradient, brush, clip, border, glass, customDraw)

    var cornerRadii: FloatArray?
        get() = visual?.cornerRadii
        set(value) {
            if (value == null && visual == null) return
            visual().cornerRadii = value
        }

    /**
     * Uniform corner radius in px when all four corners match (the common `RoundedCornerShape(r)`
     * case), avoiding an 8-element `FloatArray` (48 B) allocation.
     */
    var uniformCornerRadius: Float
        get() = visual?.uniformCornerRadius ?: 0f
        set(value) {
            if (value == 0f && visual == null) return
            visual().uniformCornerRadius = value
        }

    val hasCornerRadii: Boolean
        get() {
            val v = visual ?: return false
            return v.cornerRadii != null || v.uniformCornerRadius > 0f
        }

    /** The radius all four corners share, whichever way they turn, or 0. */
    val evenCornerRadius: Float
        get() {
            val r = cornerRadii ?: return uniformCornerRadius
            return if (r[0] == r[2] && r[2] == r[4] && r[4] == r[6]) r[0] else 0f
        }

    var elevation: Float
        get() = visual?.elevation ?: 0f
        set(value) {
            if (value == 0f && visual == null) return
            visual().elevation = value
        }

    var overlayColor: Int
        get() = visual?.overlayColor ?: 0
        set(value) {
            if (value == 0 && visual == null) return
            visual().overlayColor = value
        }

    var bgStage: Int
        get() = visual?.bgStage?.toInt() ?: -1
        set(value) {
            if (value == -1 && visual == null) return
            visual().bgStage = value.toShort()
        }

    var shadowStage: Int
        get() = visual?.shadowStage?.toInt() ?: -1
        set(value) {
            if (value == -1 && visual == null) return
            visual().shadowStage = value.toShort()
        }

    var hasGradient: Boolean
        get() = visual?.extra?.hasGradient ?: false
        set(value) {
            if (!value && visual?.extra == null) return
            visualExtra().hasGradient = value
        }

    var gradientTop: Int
        get() = visual?.extra?.gradientTop ?: 0
        set(value) {
            if (value == 0 && visual?.extra == null) return
            visualExtra().gradientTop = value
        }

    var gradientBottom: Int
        get() = visual?.extra?.gradientBottom ?: 0
        set(value) {
            if (value == 0 && visual?.extra == null) return
            visualExtra().gradientBottom = value
        }

    var brushBackground: crow.ui.Brush?
        get() = visual?.extra?.brushBackground
        set(value) {
            if (value == null && visual?.extra == null) return
            visualExtra().brushBackground = value
        }

    var shaderCache: PlatformShaderCache?
        get() = visual?.extra?.shaderCache
        set(value) {
            if (value == null && visual?.extra == null) return
            visualExtra().shaderCache = value
        }

    var clipShape: Int
        get() = visual?.extra?.clipShape ?: LNode.SHAPE_RECT
        set(value) {
            if (value == LNode.SHAPE_RECT && visual?.extra == null) return
            visualExtra().clipShape = value
        }

    var clipRadii: FloatArray?
        get() = visual?.extra?.clipRadii
        set(value) {
            if (value == null && visual?.extra == null) return
            visualExtra().clipRadii = value
        }

    var clipInsetLeft: Int
        get() = visual?.extra?.clipInsetLeft ?: 0
        set(value) {
            if (value == 0 && visual?.extra == null) return
            visualExtra().clipInsetLeft = value
        }

    var clipInsetTop: Int
        get() = visual?.extra?.clipInsetTop ?: 0
        set(value) {
            if (value == 0 && visual?.extra == null) return
            visualExtra().clipInsetTop = value
        }

    var clipInsetRight: Int
        get() = visual?.extra?.clipInsetRight ?: 0
        set(value) {
            if (value == 0 && visual?.extra == null) return
            visualExtra().clipInsetRight = value
        }

    var clipInsetBottom: Int
        get() = visual?.extra?.clipInsetBottom ?: 0
        set(value) {
            if (value == 0 && visual?.extra == null) return
            visualExtra().clipInsetBottom = value
        }

    var clipBeforeBackground: Boolean
        get() = visual?.extra?.clipBeforeBackground ?: false
        set(value) {
            if (!value && visual?.extra == null) return
            visualExtra().clipBeforeBackground = value
        }

    var clipBeforeBorder: Boolean
        get() = visual?.extra?.clipBeforeBorder ?: false
        set(value) {
            if (!value && visual?.extra == null) return
            visualExtra().clipBeforeBorder = value
        }

    var borderWidth: Float
        get() = visual?.extra?.borderWidth ?: 0f
        set(value) {
            if (value == 0f && visual?.extra == null) return
            visualExtra().borderWidth = value
        }

    var borderColor: Int
        get() = visual?.extra?.borderColor ?: 0
        set(value) {
            if (value == 0 && visual?.extra == null) return
            visualExtra().borderColor = value
        }

    var borderShape: Int
        get() = visual?.extra?.borderShape ?: LNode.SHAPE_RECT
        set(value) {
            if (value == LNode.SHAPE_RECT && visual?.extra == null) return
            visualExtra().borderShape = value
        }

    var borderRadii: FloatArray?
        get() = visual?.extra?.borderRadii
        set(value) {
            if (value == null && visual?.extra == null) return
            visualExtra().borderRadii = value
        }

    var glass: PlatformGlassSurface?
        get() = visual?.extra?.glass
        set(value) {
            if (value == null && visual?.extra == null) return
            visualExtra().glass = value
        }

    var glassStage: Int
        get() = visual?.extra?.glassStage ?: -1
        set(value) {
            if (value == -1 && visual?.extra == null) return
            visualExtra().glassStage = value
        }

    var clipStage: Int
        get() = visual?.extra?.clipStage ?: -1
        set(value) {
            if (value == -1 && visual?.extra == null) return
            visualExtra().clipStage = value
        }

    var borderStage: Int
        get() = visual?.extra?.borderStage ?: -1
        set(value) {
            if (value == -1 && visual?.extra == null) return
            visualExtra().borderStage = value
        }

    var animator: NodeAnimator?
        get() = visual?.extra?.animator
        set(value) {
            if (value == null && visual?.extra == null) return
            visualExtra().animator = value
        }

    var drawEntries: ArrayList<DrawEntry>?
        get() = visual?.extra?.drawEntries
        set(value) {
            if (value == null && visual?.extra == null) return
            visualExtra().drawEntries = value
        }

    /** The borders after the first one, in chain order (see [StackedPaint]). */
    var stackedBorders: ArrayList<StackedPaint>?
        get() = visual?.extra?.stackedBorders
        set(value) {
            if (value == null && visual?.extra == null) return
            visualExtra().stackedBorders = value
        }

    var drawWithContent: (crow.ui.ContentDrawScope.() -> Unit)?
        get() = visual?.extra?.drawWithContent
        set(value) {
            if (value == null && visual?.extra == null) return
            visualExtra().drawWithContent = value
        }

    var drawWithContentOwner: crow.signals.Owner?
        get() = visual?.extra?.drawWithContentOwner
        set(value) {
            if (value == null && visual?.extra == null) return
            visualExtra().drawWithContentOwner = value
        }

    var contentStage: Int
        get() = visual?.extra?.contentStage ?: -1
        set(value) {
            if (value == -1 && visual?.extra == null) return
            visualExtra().contentStage = value
        }

    var drawReaction: crow.signals.Reaction?
        get() = visual?.extra?.drawReaction
        set(value) {
            if (value == null && visual?.extra == null) return
            visualExtra().drawReaction = value
        }

    var throughGlassReaction: crow.signals.Reaction?
        get() = visual?.extra?.throughGlassReaction
        set(value) {
            if (value == null && visual?.extra == null) return
            visualExtra().throughGlassReaction = value
        }

    var drawScope: crow.ui.DrawScope?
        get() = visual?.extra?.drawScope
        set(value) {
            if (value == null && visual?.extra == null) return
            visualExtra().drawScope = value
        }

    var contentDrawScope: crow.ui.ContentDrawScope?
        get() = visual?.extra?.contentDrawScope
        set(value) {
            if (value == null && visual?.extra == null) return
            visualExtra().contentDrawScope = value
        }

    var drawDensity: Float
        get() = visual?.extra?.drawDensity ?: 1f
        set(value) {
            if (value == 1f && visual?.extra == null) return
            visualExtra().drawDensity = value
        }

    var drawPass: (() -> Unit)?
        get() = visual?.extra?.drawPass
        set(value) {
            if (value == null && visual?.extra == null) return
            visualExtra().drawPass = value
        }

    var passCanvas: PlatformCanvas?
        get() = visual?.extra?.passCanvas
        set(value) {
            if (value == null && visual?.extra == null) return
            visualExtra().passCanvas = value
        }

    var passX: Float
        get() = visual?.extra?.passX ?: 0f
        set(value) {
            if (value == 0f && visual?.extra == null) return
            visualExtra().passX = value
        }

    var passY: Float
        get() = visual?.extra?.passY ?: 0f
        set(value) {
            if (value == 0f && visual?.extra == null) return
            visualExtra().passY = value
        }

    // --- Placement & size callbacks ---------------------------------------------------------

    var onSizeChanged: ((width: Int, height: Int) -> Unit)?
        get() = misc?.callbacks?.onSizeChanged
        set(value) {
            if (value == null && misc?.callbacks == null) return
            callbacks().onSizeChanged = value
        }

    var lastSizeWidth: Int
        get() = misc?.callbacks?.lastSizeWidth ?: -1
        set(value) {
            if (value == -1 && misc?.callbacks == null) return
            callbacks().lastSizeWidth = value
        }

    var lastSizeHeight: Int
        get() = misc?.callbacks?.lastSizeHeight ?: -1
        set(value) {
            if (value == -1 && misc?.callbacks == null) return
            callbacks().lastSizeHeight = value
        }

    var pendingWidth: Int
        get() = misc?.callbacks?.pendingWidth ?: 0
        set(value) {
            if (value == 0 && misc?.callbacks == null) return
            callbacks().pendingWidth = value
        }

    var pendingHeight: Int
        get() = misc?.callbacks?.pendingHeight ?: 0
        set(value) {
            if (value == 0 && misc?.callbacks == null) return
            callbacks().pendingHeight = value
        }

    var sizeChangedStage: Int
        get() = misc?.callbacks?.sizeChangedStage ?: -1
        set(value) {
            if (value == -1 && misc?.callbacks == null) return
            callbacks().sizeChangedStage = value
        }

    var onPlaced: ((x: Int, y: Int, width: Int, height: Int) -> Unit)?
        get() = misc?.callbacks?.onPlaced
        set(value) {
            if (value == null && misc?.callbacks == null) return
            callbacks().onPlaced = value
        }

    var lastPlacedX: Int
        get() = misc?.callbacks?.lastPlacedX ?: 0
        set(value) {
            if (value == 0 && misc?.callbacks == null) return
            callbacks().lastPlacedX = value
        }

    var lastPlacedY: Int
        get() = misc?.callbacks?.lastPlacedY ?: 0
        set(value) {
            if (value == 0 && misc?.callbacks == null) return
            callbacks().lastPlacedY = value
        }

    var lastPlacedW: Int
        get() = misc?.callbacks?.lastPlacedW ?: -1
        set(value) {
            if (value == -1 && misc?.callbacks == null) return
            callbacks().lastPlacedW = value
        }

    var lastPlacedH: Int
        get() = misc?.callbacks?.lastPlacedH ?: -1
        set(value) {
            if (value == -1 && misc?.callbacks == null) return
            callbacks().lastPlacedH = value
        }

    var lastPlacedRtl: Boolean
        get() = misc?.callbacks?.lastPlacedRtl ?: false
        set(value) {
            if (!value && misc?.callbacks == null) return
            callbacks().lastPlacedRtl = value
        }

    var placedStage: Int
        get() = misc?.callbacks?.placedStage ?: -1
        set(value) {
            if (value == -1 && misc?.callbacks == null) return
            callbacks().placedStage = value
        }

    var onGloballyPositioned: ((rootX: Int, rootY: Int, width: Int, height: Int) -> Unit)?
        get() = misc?.callbacks?.onGloballyPositioned
        set(value) {
            if (value == null && misc?.callbacks == null) return
            callbacks().onGloballyPositioned = value
        }

    var lastGlobalX: Int
        get() = misc?.callbacks?.lastGlobalX ?: 0
        set(value) {
            if (value == 0 && misc?.callbacks == null) return
            callbacks().lastGlobalX = value
        }

    var lastGlobalY: Int
        get() = misc?.callbacks?.lastGlobalY ?: 0
        set(value) {
            if (value == 0 && misc?.callbacks == null) return
            callbacks().lastGlobalY = value
        }

    var lastGlobalW: Int
        get() = misc?.callbacks?.lastGlobalW ?: -1
        set(value) {
            if (value == -1 && misc?.callbacks == null) return
            callbacks().lastGlobalW = value
        }

    var lastGlobalH: Int
        get() = misc?.callbacks?.lastGlobalH ?: -1
        set(value) {
            if (value == -1 && misc?.callbacks == null) return
            callbacks().lastGlobalH = value
        }

    var globalPosStage: Int
        get() = misc?.callbacks?.globalPosStage ?: -1
        set(value) {
            if (value == -1 && misc?.callbacks == null) return
            callbacks().globalPosStage = value
        }

    private companion object {
        const val SEM_HIDDEN: Int = 1 shl 0
        const val SEM_SUBTREE_TOUCH: Int = 1 shl 1
        const val SEM_SELECTED: Int = 1 shl 2
        const val SEM_HAS_POPUP: Int = 1 shl 3
        const val SEM_ERROR_ANCHOR_ACTIVE: Int = 1 shl 4
        const val SEM_AGENT_SECRET: Int = 1 shl 5
        const val SEM_AGENT_HIDDEN: Int = 1 shl 6
        const val SEM_OPENS_MENU: Int = 1 shl 7
    }
}

internal class NodeLayoutExt {
    var dirtyChildren: ArrayList<LNode>? = null
    var extra: NodeLayoutExtra? = null
    var marginLeft: Int = 0
    var marginTop: Int = 0
    var marginRight: Int = 0
    var marginBottom: Int = 0
    var spacing: Int = 0
    var widthFraction: Float = 1f
    var arrangement: Byte = LNode.ARRANGE_START.toByte()
    var childAlignBox: Byte = LNode.ALIGN_UNSET.toByte()
    var childAlignVertical: Byte = LNode.ALIGN_UNSET.toByte()
    var childAlignHorizontal: Byte = LNode.ALIGN_UNSET.toByte()
}

internal class NodeLayoutExtra {
    var dynamicPaddings: ArrayList<DynamicPadding>? = null
    var paddedInsets: Int = 0
    var measureHooks: ArrayList<() -> Unit>? = null
    var layoutChain: ArrayList<LayoutOp>? = null
    var stageConstraints: IntArray? = null
    var stageBounds: IntArray? = null
    var chainMinX: Int = 0
    var chainMinY: Int = 0
    var chainMaxX: Int = 0
    var chainMaxY: Int = 0
    var lastInnerMaxW: Int = 0
    var intrinsicCache: IntArray? = null
    var unplaced: Boolean = false
    var layoutId: Any? = null
    var customPlaceable: Any? = null
}

internal class NodeVisualExt {
    var cornerRadii: FloatArray? = null
    var extra: NodeVisualExtra? = null
    var uniformCornerRadius: Float = 0f
    var elevation: Float = 0f
    var overlayColor: Int = 0
    var bgStage: Short = -1
    var shadowStage: Short = -1
}

internal class NodeVisualExtra {
    var hasGradient: Boolean = false
    var gradientTop: Int = 0
    var gradientBottom: Int = 0
    var brushBackground: crow.ui.Brush? = null
    var shaderCache: PlatformShaderCache? = null
    var clipShape: Int = LNode.SHAPE_RECT
    var clipRadii: FloatArray? = null
    var clipInsetLeft: Int = 0
    var clipInsetTop: Int = 0
    var clipInsetRight: Int = 0
    var clipInsetBottom: Int = 0
    var clipBeforeBackground: Boolean = false
    var clipBeforeBorder: Boolean = false
    var borderWidth: Float = 0f
    var borderColor: Int = 0
    var borderShape: Int = LNode.SHAPE_RECT
    var borderRadii: FloatArray? = null
    var glass: PlatformGlassSurface? = null
    var glassStage: Int = -1
    var clipStage: Int = -1
    var borderStage: Int = -1
    var animator: NodeAnimator? = null
    var drawEntries: ArrayList<DrawEntry>? = null
    var stackedBorders: ArrayList<StackedPaint>? = null
    var drawWithContent: (crow.ui.ContentDrawScope.() -> Unit)? = null
    var drawWithContentOwner: crow.signals.Owner? = null
    var contentStage: Int = -1
    var drawReaction: crow.signals.Reaction? = null
    var throughGlassReaction: crow.signals.Reaction? = null
    var drawScope: crow.ui.DrawScope? = null
    var contentDrawScope: crow.ui.ContentDrawScope? = null
    var drawDensity: Float = 1f
    var drawPass: (() -> Unit)? = null
    var passCanvas: PlatformCanvas? = null
    var passX: Float = 0f
    var passY: Float = 0f
}

internal class NodeLayerExt {
    var layer: PlatformRenderLayer? = null
    var reach: LayerReach? = null
    var extra: NodeLayerExtra? = null
    var contentChanges: Int = 0
}

internal class NodeLayerExtra {
    var replayLayer: PlatformRenderLayer? = null
    var replayGeneration: Long = -1L
    var chunks: Array<PlatformRenderLayer?>? = null
    var chunkDirty: BooleanArray? = null
    var chunkWidth: Int = -1
    var chunksStale: Boolean = true
    var hasLayerProps: Boolean = false
    var layerAlpha: Float = 1f
    var layerTx: Float = 0f
    var layerTy: Float = 0f
    var layerScaleX: Float = 1f
    var layerScaleY: Float = 1f
    var layerRotation: Float = 0f
    var layerRotationX: Float = 0f
    var layerRotationY: Float = 0f
    var layerCameraDistance: Float = 8f
    var layerPivotX: Float = 0.5f
    var layerPivotY: Float = 0.5f
    var layerCornerTopStart: Float = 0f
    var layerCornerTopEnd: Float = 0f
    var layerCornerBottomEnd: Float = 0f
    var layerCornerBottomStart: Float = 0f
    var layerScrimAlpha: Float = 0f
    var layerScrimColor: Int = 0xFF000000.toInt()
    var layerShadowElevation: Float = 0f
    var layerEdgeShadowAlpha: Float = 0f
    var layerZIndex: Float = 0f
    var layerOffscreen: Boolean = false
    var boundsTx: Float = 0f
    var boundsTy: Float = 0f
    var layerBlurRadiusPx: Float = 0f
    var cachedBlurRadiusPx: Float = 0f
    var cachedBlurEffect: Any? = null
    var layerRenderEffect: Any? = null
    var placeDx: Int = 0
    var placeDy: Int = 0
    var hasLayerClip: Boolean = false
    var layerClipLeft: Int = 0
    var layerClipTop: Int = 0
    var layerClipRight: Int = 0
    var layerClipBottom: Int = 0
    var layerClipRadius: Float = 0f
    var concealed: Boolean = false
}

internal class NodeInputExt {
    var onClick: (() -> Unit)? = null
    var clickOwner: crow.signals.Owner? = null
    var handlerOwner: crow.signals.Owner? = null
    var interaction: crow.style.Interaction? = null
    var onPressedChanged: ((Boolean) -> Unit)? = null
    var extra: NodeInputExtra? = null
    var clickStage: Short = -1
    var feedsInteraction: Boolean = false
}

internal class NodeInputExtra {
    var clickLabel: String? = null
    var onLongClick: (() -> Unit)? = null
    var longClickLabel: String? = null
    var onDoubleClick: (() -> Unit)? = null
    var doubleClickLabel: String? = null
    var touchLongClick: Boolean = false
    var textSelection: TextSelectionController? = null
    var selectionDisabled: Boolean = false
    var hapticOnLongClick: Boolean = true
    var horizontalDrag: DragHandler? = null
    var verticalDrag: DragHandler? = null
    var drag2D: Drag2DHandler? = null
    var extraPressedChanged: ArrayList<(Boolean) -> Unit>? = null
    var onHoveredChanged: ArrayList<(Boolean) -> Unit>? = null
    var onFocusChanged: ArrayList<(Boolean, Boolean) -> Unit>? = null
    var onKeyEvent: ArrayList<(crow.ui.PlatformKeyEvent) -> Boolean>? = null
    var indication: crow.ui.Indication? = null
    var indicationOwner: crow.signals.Owner? = null
    var interactionState: crow.ui.InteractionState? = null
    var indicationStage: Int = -1
    var rovingGroup: RovingGroupDelegate? = null
    var rovingContainer: RovingGroupDelegate? = null
    var hitFilter: ((Int, Int) -> Boolean)? = null
    var lastPointerLocalX: Float = Float.NaN
    var lastPointerLocalY: Float = Float.NaN
    var transformHandler: TransformHandler? = null
}

internal class NodeSemanticsExt {
    var contentDescription: String? = null
    var extra: NodeSemanticsExtra? = null
    var accessibilityId: Int = 0
    var minTouchTargetPx: Int = 0
    private var flags: Byte = 0

    fun hasFlag(mask: Int): Boolean = (flags.toInt() and mask) != 0

    fun setFlag(mask: Int, on: Boolean) {
        val cur = flags.toInt()
        flags = (if (on) cur or mask else cur and mask.inv()).toByte()
    }
}

internal class NodeSemanticsExtra {
    var stateDescription: String? = null
    var liveRegion: Int = 0
    var rangeInfo: FloatArray? = null
    var rangeStep: Float = 0f
    var rangeSetValue: ((Float) -> Unit)? = null
    var rangeBoundsInfo: FloatArray? = null
    var rangeBoundsStep: Float = 0f
    var rangeSetBounds: ((Float, Float) -> Unit)? = null
    var fieldLabel: String? = null
    var errorMessage: String? = null
    var labelAnchor: crow.ui.AnchorRef? = null
    var errorAnchor: crow.ui.AnchorRef? = null
    var agentConfirmReason: String? = null
    var pagerCount: Int = -1
    var pagerCurrentPage: Int = 0
    var pagerLabelProvider: ((Int) -> String)? = null
    var pagerSelectPage: ((Int) -> Boolean)? = null
    var semanticsActions: ArrayList<SemanticsAction>? = null
}

internal class NodeMiscExt {
    var host: PlatformHost? = null
    var nodeOwner: crow.signals.Owner? = null
    var scroll: NodeScrollExt? = null
    var callbacks: NodeCallbacksExt? = null
}

internal class NodeScrollExt {
    var scrollY: Int = 0
    var maxScrollY: Int = 0
    var scrollX: Int = 0
    var maxScrollX: Int = 0
    var onScrollChange: ((value: Int, maxValue: Int) -> Unit)? = null
    var onScrollTouchInterrupt: (() -> Boolean)? = null
    var overscroll: PlatformOverscroll? = null
    var nestedScrollConnections: ArrayList<crow.ui.NestedScrollConnection>? = null
}

internal class NodeCallbacksExt {
    var onSizeChanged: ((width: Int, height: Int) -> Unit)? = null
    var lastSizeWidth: Int = -1
    var lastSizeHeight: Int = -1
    var pendingWidth: Int = 0
    var pendingHeight: Int = 0
    var sizeChangedStage: Int = -1
    var onPlaced: ((x: Int, y: Int, width: Int, height: Int) -> Unit)? = null
    var lastPlacedX: Int = 0
    var lastPlacedY: Int = 0
    var lastPlacedW: Int = -1
    var lastPlacedH: Int = -1
    var lastPlacedRtl: Boolean = false
    var placedStage: Int = -1
    var onGloballyPositioned: ((rootX: Int, rootY: Int, width: Int, height: Int) -> Unit)? = null
    var lastGlobalX: Int = 0
    var lastGlobalY: Int = 0
    var lastGlobalW: Int = -1
    var lastGlobalH: Int = -1
    var globalPosStage: Int = -1
}
