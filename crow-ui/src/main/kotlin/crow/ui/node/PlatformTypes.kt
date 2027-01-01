package crow.ui.node

import android.graphics.Canvas
import android.graphics.RenderNode
import android.os.Build
import android.view.View
import crow.ui.NodeShaderCache
import crow.ui.ShaderClock
import crow.ui.UiEnv
import crow.ui.glassArrow

public typealias PlatformCanvas = Canvas

internal typealias PlatformHost = CrowView

internal typealias PlatformRenderLayer = RenderNode

internal typealias PlatformOverscroll = OverscrollEffect

internal typealias PlatformGlassSurface = GlassSurface

internal typealias PlatformShaderCache = NodeShaderCache

internal val PlatformHost.hostRoot: LNode?
    get() = root

internal var PlatformHost.hostOverlayLayerRoot: LNode?
    get() = overlayLayerRoot
    set(value) {
        overlayLayerRoot = value
    }

internal val PlatformHost.hostDirtyLayers: ArrayList<LNode>
    get() = dirtyLayers

internal val PlatformHost.hostBeforeDraw: ArrayList<() -> Unit>
    get() = beforeDraw

internal val PlatformHost.hostAfterDraw: ArrayList<() -> Unit>
    get() = afterDraw

internal val PlatformHost.hostHasDrawnOnce: Boolean
    get() = hasDrawnOnce

internal val PlatformHost.hostTouchDownHooks: ArrayList<() -> Unit>
    get() = touchDownHooks

internal val PlatformHost.hostOverlays: ArrayList<(PlatformCanvas) -> Unit>
    get() = overlays

internal val PlatformHost.hostFocus: FocusManager
    get() = focus

internal val PlatformHost.hostIsRtl: Boolean
    get() = layoutDirectionSignal.peek() == crow.runtime.LayoutDirection.Rtl

internal val PlatformHost.hostIsVisible: Boolean
    get() = visibility == View.VISIBLE

internal val PlatformHost.hostIsLayoutRequested: Boolean
    get() = isLayoutRequested

internal var PlatformHost.hostLastInteractionUptimeMillis: Long
    get() = lastUserInteractionUptimeMillis
    set(value) {
        lastUserInteractionUptimeMillis = value
    }

internal fun PlatformHost.hostRequestLayoutOnce(fromOverlay: Boolean = false) {
    requestLayoutOnce(fromOverlay)
}

internal fun PlatformHost.hostInvalidateOnce(fromOverlay: Boolean = false) {
    invalidateOnce(fromOverlay)
}

internal fun PlatformHost.hostInvalidateLayers(fromOverlay: Boolean = false) {
    invalidateLayers(fromOverlay)
}

internal fun PlatformHost.hostInvalidate() {
    invalidate()
}

internal fun PlatformHost.hostPostInvalidateOnAnimation() {
    postInvalidateOnAnimation()
}

internal fun PlatformHost.hostPost(action: () -> Unit): Boolean = post(action)

internal fun PlatformHost.hostCancelFling(node: LNode) {
    cancelFling(node)
}

internal val PlatformHost.hostIsHolding: Boolean
    get() = isHolding

internal fun PlatformHost.hostCancelTouches() {
    cancelTouches()
}

internal fun PlatformHost.hostNotifyAccessibilityContentChanged() {
    notifyAccessibilityContentChanged()
}

internal fun PlatformHost.hostFocusRefreshed(node: LNode) {
    focusRefreshed(node)
}

internal fun PlatformHost.hostFocusMoved(old: LNode?, new: LNode?) {
    focusMoved(old, new)
}

internal fun PlatformHost.hostFocusLostToExternalView(old: LNode) {
    focusLostToExternalView(old)
}

internal var PlatformHost.hostEscapeHandler: (() -> Boolean)?
    get() = escapeHandler
    set(value) {
        escapeHandler = value
    }

internal var PlatformHost.hostTouchDownListener: ((Int, Int) -> Unit)?
    get() = touchDownListener
    set(value) {
        touchDownListener = value
    }

internal val PlatformHost.hostHasAccessibilityProvider: Boolean
    get() = accessibilityProvider != null

internal fun PlatformHost.hostAccessibilityFocusedNode(): LNode? =
    accessibilityProvider?.accessibilityFocusedNode()

internal fun PlatformHost.hostOnOverlayOpened(node: OverlayEntryNode) {
    accessibilityProvider?.onOverlayOpened(node)
}

internal fun PlatformHost.hostOnOverlayClosed(node: OverlayEntryNode) {
    accessibilityProvider?.onOverlayClosed(node)
}

internal fun PlatformHost.hostRequestAccessibilityFocus(node: LNode): Boolean =
    accessibilityProvider?.requestAccessibilityFocus(node) == true

internal val PlatformShaderCache.hasActiveTimer: Boolean
    get() = timer != null

internal fun PlatformShaderCache.pauseShader() {
    pause()
}

internal fun LNode.platformClipCanvasToShape(canvas: PlatformCanvas, width: Float, height: Float) {
    clipCanvasToShape(canvas, width, height)
}

internal fun supportsHardwareLayers(): Boolean = Build.VERSION.SDK_INT >= 29

internal fun layerHasDisplayList(layer: PlatformRenderLayer): Boolean =
    Build.VERSION.SDK_INT >= 29 && layer.hasDisplayList()

/** Whether [layer] was recorded at [node]'s present size (its bounds have room around that). */
internal fun layerMatchesSize(layer: PlatformRenderLayer, node: LNode): Boolean {
    if (Build.VERSION.SDK_INT < 29) return false
    val r = node.extOrNull?.layerReach
    return layer.width == node.measuredWidth + (r?.left ?: 0) + (r?.right ?: 0) &&
        layer.height == node.measuredHeight + (r?.top ?: 0) + (r?.bottom ?: 0)
}

internal fun setPlatformLayerElevation(layer: PlatformRenderLayer, elevationPx: Float) {
    if (Build.VERSION.SDK_INT >= 29) {
        layer.setElevation(elevationPx)
    }
}

internal fun applyPlatformLayerProperties(node: LNode, layer: PlatformRenderLayer, e: NodeExt) {
    node.applyLayerPropertiesAndroid(layer, e)
}

internal fun pruneInactiveShaderClock() {
    ShaderClock.pruneInactive()
}

internal fun resetPlatformShaderClock() {
    ShaderClock.reset()
}

internal fun createPlatformShaderCache(node: LNode): PlatformShaderCache = NodeShaderCache(node)

internal fun LNode.platformDrawContentAndChildren(canvas: PlatformCanvas, ox: Float, oy: Float) {
    drawContentAndChildren(canvas, ox, oy)
}

internal fun LNode.platformDrawSelf(canvas: PlatformCanvas, ox: Float, oy: Float) {
    drawSelf(canvas, ox, oy)
}

internal fun createPlatformIconNode(env: UiEnv, sizePx: Int, sizeDp: Float): IconNode =
    IconNode(sizePx, env.context, sizeDp)

private fun glassRegistryOf(env: UiEnv): GlassRegistry? {
    val host = env.overlays?.view ?: return null
    return host.glassRegistry ?: GlassRegistry(host).also { host.glassRegistry = it }
}

internal fun attachPlatformGlass(
    node: LNode,
    env: UiEnv,
    style: crow.ui.GlassStyle,
    shape: crow.ui.Shape,
    id: Any?,
    tone: crow.ui.GlassTone?,
    group: PlatformGlassSurface?,
): () -> Unit {
    val surface = GlassSurface(node, style, shape, env.density, group = group, id = id)
    if (tone != null) {
        val known = crow.signals.untrack { crow.ui.LocalSurfaceTone.current }
        if (known != null) {
            val tint = (group?.style ?: style).tint
            val a = (tint ushr 24) / 255f
            val tintLum =
                (0.2126f * (tint shr 16 and 0xFF) +
                    0.7152f * (tint shr 8 and 0xFF) +
                    0.0722f * (tint and 0xFF)) / 255f
            tone.snap(known * (1f - a) + tintLum * a)
        } else {
            surface.tone = tone
        }
    }
    node.setGlass(surface)
    if (surface.drawnByGroup && group != null) {
        group.addMember(surface)
        return {
            group.removeMember(surface)
            node.setGlass(null)
        }
    }
    val registry = glassRegistryOf(env)
    registry?.add(surface)
    return {
        registry?.remove(surface)
        node.setGlass(null)
    }
}

internal fun attachPlatformBalloonGlass(
    node: LNode,
    env: UiEnv,
    scope: crow.ui.BalloonScope,
    style: crow.ui.GlassStyle,
    tone: crow.ui.GlassTone?,
): () -> Unit {
    val surface =
        GlassSurface(node, style, crow.ui.RoundedCornerShape(scope.cornerRadius), env.density)
    surface.tone = tone
    val arrow = FloatArray(7)
    surface.arrowSource = {
        val g = scope.geometry.peek()
        if (g == null) {
            null
        } else {
            surface.inset = g.inset
            g.glassArrow(arrow)
            arrow
        }
    }
    node.setGlass(surface)
    val registry = glassRegistryOf(env)
    registry?.add(surface)
    return {
        registry?.remove(surface)
        node.setGlass(null)
    }
}

internal fun attachPlatformScrollEdge(
    node: LNode,
    env: UiEnv,
    edge: crow.ui.ScrollEdge,
    color: () -> Int,
    blur: crow.ui.Dp,
): () -> Unit {
    val style =
        crow.ui.GlassStyle(blur = blur, shadow = null, tint = 0, rim = 0, continuousCorners = false)
    val surface =
        GlassSurface(
            node,
            style,
            crow.ui.Shape.Rectangle,
            env.density,
            edge =
                if (edge == crow.ui.ScrollEdge.Top) GlassSurface.EDGE_TOP
                else GlassSurface.EDGE_BOTTOM,
            edgeColor = color,
        )
    node.setGlass(surface)
    val registry = glassRegistryOf(env)
    registry?.add(surface)
    return {
        registry?.remove(surface)
        node.setGlass(null)
    }
}

internal fun updatePlatformGlassStyle(node: LNode, style: crow.ui.GlassStyle) {
    node.glassSurface?.style = style
}

internal fun morphPlatformGlass(node: LNode, env: UiEnv, to: crow.ui.GlassMorphScope) {
    val surface = node.glassSurface ?: return
    if (
        surface.morphTo(
            to.scaleX,
            to.scaleY,
            to.translationX,
            to.translationY,
            to.cornerRadius,
        )
    )
        env.overlays?.view?.invalidateEffects()
}

internal fun attachPlatformGlassGroup(
    node: LNode,
    env: UiEnv,
    handle: crow.ui.GlassGroupHandle,
    style: crow.ui.GlassStyle,
    spacing: crow.ui.Dp,
): () -> Unit {
    val surface =
        GlassSurface(
            node,
            style,
            crow.ui.Shape.Rectangle,
            env.density,
            isGroup = true,
            spacing = spacing.value * env.density,
        )
    handle.surface = surface
    node.setGlass(surface)
    val registry = glassRegistryOf(env)
    registry?.add(surface)
    return {
        registry?.remove(surface)
        node.setGlass(null)
        handle.surface = null
    }
}
