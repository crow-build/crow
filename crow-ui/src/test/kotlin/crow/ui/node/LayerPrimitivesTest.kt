package crow.ui.node

import android.graphics.Bitmap
import android.graphics.Canvas
import android.util.DisplayMetrics
import androidx.test.core.app.ApplicationProvider
import crow.runtime.DisplayCorners
import crow.runtime.invokeUi
import crow.signals.flush
import crow.signals.root
import crow.signals.signal
import crow.ui.Box
import crow.ui.Modifier
import crow.ui.UiEnv
import crow.ui.UiNodeScope
import crow.ui.background
import crow.ui.dp
import crow.ui.graphicsLayer
import crow.ui.size
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class LayerPrimitivesTest {

    private fun testEnv(): UiEnv {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val dm =
            DisplayMetrics().apply {
                density = 2f
                widthPixels = 400
                heightPixels = 800
            }
        return UiEnv(dm, ctx)
    }

    @Test
    fun extendedLayerPropertiesUpdateReactivelyAndResolveRtlCorners() {
        val env = testEnv()
        val container = LNode(LNode.BOX).apply { isRtl = true }
        val rotY = signal(0f)
        val scrim = signal(0f)
        val edge = signal(0f)
        val z = signal(0f)
        val corners =
            signal(DisplayCorners(topStart = 20f, topEnd = 8f, bottomEnd = 4f, bottomStart = 12f))

        root {
            invokeUi(
                {
                    Box(
                        Modifier.size(100.dp, 100.dp).background(0xFF3366CC.toInt()).graphicsLayer {
                            rotationX = 12f
                            rotationY = rotY.value
                            cameraDistance = 12f
                            setCornerRadii(corners.value)
                            scrimAlpha = scrim.value
                            scrimColor = 0xFF112233.toInt()
                            shadowElevation = 16f
                            edgeShadowAlpha = edge.value
                            zIndex = z.value
                        }
                    ) {}
                },
                UiNodeScope(container, env, null, null, 0),
            )
        }
        flush()

        val node = container.children!![0]
        container.measure(200, 200)
        container.place()

        // RTL mirrors topStart -> topRight, topEnd -> topLeft, bottomStart -> bottomRight,
        // bottomEnd -> bottomLeft.
        assertEquals(12f, node.layerRotationX)
        assertEquals(0f, node.layerRotationY)
        assertEquals(12f, node.layerCameraDistance)
        assertEquals(8f, node.layerCornerTopLeft)
        assertEquals(20f, node.layerCornerTopRight)
        assertEquals(12f, node.layerCornerBottomRight)
        assertEquals(4f, node.layerCornerBottomLeft)
        assertEquals(16f, node.layerShadowElevation)
        assertEquals(0xFF112233.toInt(), node.layerScrimColor)

        // Reactive layer updates do not dirty layout.
        rotY.value = 35f
        scrim.value = 0.25f
        edge.value = 0.18f
        z.value = 5f
        flush()

        assertEquals(35f, node.layerRotationY)
        assertEquals(0.25f, node.layerScrimAlpha)
        assertEquals(0.18f, node.layerEdgeShadowAlpha)
        assertEquals(5f, node.layerZIndex)
        assertTrue(node.hasLayerScale)

        // Software Canvas draw succeeds cleanly with scrim, edge shadow, and rounded corner clip.
        val bmp = Bitmap.createBitmap(200, 200, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        node.draw(canvas, 0f, 0f)
        bmp.recycle()
    }

    @Test
    fun siblingZIndexControlsDrawOrder() {
        val env = testEnv()
        val container = LNode(LNode.BOX)

        root {
            invokeUi(
                {
                    Box(
                        Modifier.size(40.dp, 40.dp).background(0xFFFF0000.toInt()).graphicsLayer {
                            zIndex = 2f
                        }
                    ) {}
                    Box(
                        Modifier.size(40.dp, 40.dp).background(0xFF0000FF.toInt()).graphicsLayer {
                            zIndex = 1f
                        }
                    ) {}
                },
                UiNodeScope(container, env, null, null, 0),
            )
        }
        flush()

        container.measure(200, 200)
        container.place()
        val bmp = Bitmap.createBitmap(100, 100, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        container.draw(canvas, 0f, 0f)
        // First child (red, zIndex=2) must paint on top of second child (blue, zIndex=1).
        assertEquals(0xFFFF0000.toInt(), bmp.getPixel(10, 10))
        bmp.recycle()
    }
}
