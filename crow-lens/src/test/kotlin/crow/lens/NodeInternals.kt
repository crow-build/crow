package crow.lens

import android.graphics.Bitmap
import android.graphics.Canvas
import crow.ui.GlassStyle
import crow.ui.node.LNode
import crow.ui.test.HeadlessApp

// Node state that is internal to crow-ui, read by reflection. A getter that moves or is renamed
// throws here instead of reading as "no glass".
private val nodeLayer = Class.forName("crow.ui.node.LNodeLayerKt")
private val getGlassSurface = nodeLayer.declaredMethods.single { it.name == "getGlassSurface" }
private val getOffsetX = nodeLayer.declaredMethods.single { it.name == "getOffsetX" }

/** The style of the glass [node] draws, or null when it has none. */
internal fun glassStyleOf(node: LNode): GlassStyle? {
    val surface = getGlassSurface.invoke(null, node) ?: return null
    val style = surface.javaClass.declaredFields.single { it.type == GlassStyle::class.java }
    style.isAccessible = true
    return style.get(surface) as GlassStyle?
}

/** The placement offset of [node] in px (`Modifier.offset`). */
internal fun offsetXOf(node: LNode): Int = getOffsetX.invoke(null, node) as Int

/** What the app looks like now. */
internal fun HeadlessApp.pixels(): Bitmap {
    val bitmap = Bitmap.createBitmap(widthPx, heightPx, Bitmap.Config.ARGB_8888)
    host.draw(Canvas(bitmap))
    return bitmap
}
