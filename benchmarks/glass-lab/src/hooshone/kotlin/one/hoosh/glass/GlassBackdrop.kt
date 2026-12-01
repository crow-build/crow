package one.hoosh.glass

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.GlobalPositionAwareModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.invalidateDraw
import androidx.compose.ui.unit.IntSize

/**
 * What glass surfaces show through: the content under [glassSource], recorded into one layer.
 *
 * The content is drawn once per frame, into the layer, and the layer is drawn in its place. Glass
 * surfaces draw the same layer again by reference (a display-list reference, not a re-record), so
 * scrolling or streaming text under the glass costs no extra recording, and every surface on the
 * screen shares the one backdrop.
 */
@Stable
class GlassBackdrop
internal constructor(internal val layer: GraphicsLayer, internal val background: Color) {
    /** Where the recorded content sits in the window; glass surfaces read it to line up. */
    internal var origin by mutableStateOf<Offset?>(null)
}

/**
 * One per screen. [background] is painted under the content, so the glass never sees through to
 * nothing.
 */
@Composable
fun rememberGlassBackdrop(background: Color): GlassBackdrop {
    val layer = rememberGraphicsLayer()
    return remember(layer, background) { GlassBackdrop(layer, background) }
}

/**
 * Records this composable's content as the [backdrop]. Glass surfaces must not be inside it: they
 * float over it as siblings, so a surface never samples itself.
 */
fun Modifier.glassSource(backdrop: GlassBackdrop): Modifier = this then GlassSourceElement(backdrop)

private data class GlassSourceElement(val backdrop: GlassBackdrop) :
    ModifierNodeElement<GlassSourceNode>() {
    override fun create() = GlassSourceNode(backdrop)

    override fun update(node: GlassSourceNode) {
        if (node.backdrop !== backdrop) {
            node.backdrop.origin = null
            node.backdrop = backdrop
            node.invalidateDraw()
        }
    }
}

private class GlassSourceNode(var backdrop: GlassBackdrop) :
    Modifier.Node(), DrawModifierNode, GlobalPositionAwareModifierNode {
    override fun ContentDrawScope.draw() {
        val layer = backdrop.layer
        val background = backdrop.background
        layer.record(IntSize(size.width.toInt(), size.height.toInt())) {
            if (background.alpha > 0f) drawRect(background)
            this@draw.drawContent()
        }
        drawLayer(layer)
    }

    override fun onGloballyPositioned(coordinates: LayoutCoordinates) {
        if (!coordinates.isAttached) return
        val origin = coordinates.positionInWindow()
        if (backdrop.origin != origin) backdrop.origin = origin
    }

    override fun onDetach() {
        backdrop.origin = null
    }
}
