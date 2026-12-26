package crow.ui.node

import android.graphics.RenderNode
import crow.ui.Box
import crow.ui.CircleShape
import crow.ui.Modifier
import crow.ui.RoundedCornerShape
import crow.ui.background
import crow.ui.dp
import crow.ui.graphicsLayer
import crow.ui.shadow
import crow.ui.size
import crow.ui.test.headless
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * An elevated node must really cast a shadow. [RenderNode.hasShadow] is the platform's own answer:
 * elevation, a usable outline, and an outline that isn't transparent. Found on a phone: every
 * outline kept its default alpha of 0, so no `Modifier.shadow` ever drew one.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ShadowCastTest {

    private fun castsShadow(modifier: Modifier): Boolean =
        headless(widthDp = 200, heightDp = 200, density = 1f) {
                Box(Modifier.size(200.dp, 200.dp)) { Box(modifier) }
            }
            .use { app ->
                app.settle()
                val rn = RenderNode("shadow-cast-test-hw")
                rn.setPosition(0, 0, app.widthPx, app.heightPx)
                val c = rn.beginRecording()
                try {
                    app.host.draw(c)
                } finally {
                    rn.endRecording()
                }
                val layer = app.root.child(0).child(0).extOrNull?.layer
                checkNotNull(layer) { "the box draws through a layer" }.hasShadow()
            }

    private val white = 0xFFFFFFFF.toInt()

    @Test
    fun modifierShadowCastsForEveryShape() {
        val size = Modifier.size(80.dp, 80.dp)
        assertTrue(castsShadow(size.shadow(4.dp).background(white)), "rectangle")
        for (shape in listOf(RoundedCornerShape(14.dp), CircleShape)) assertTrue(
            castsShadow(size.shadow(4.dp, shape).background(white, shape)),
            "$shape",
        )
        val uneven = RoundedCornerShape(bottomStart = 24.dp, bottomEnd = 24.dp)
        assertTrue(castsShadow(size.shadow(4.dp, uneven).background(white, uneven)), "uneven")
    }

    @Test
    fun graphicsLayerShadowElevationCasts() {
        val size = Modifier.size(80.dp, 80.dp).background(white)
        assertTrue(castsShadow(size.graphicsLayer { shadowElevation = 8f }))
    }

    @Test
    fun aLayerWithoutElevationCastsNothing() {
        assertFalse(
            castsShadow(Modifier.size(80.dp, 80.dp).background(white).graphicsLayer { alpha = 0.99f })
        )
    }
}
