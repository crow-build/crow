package crow.ui.node

import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.ui.Box
import crow.ui.Modifier
import crow.ui.dp
import crow.ui.graphicsLayer
import crow.ui.size
import crow.ui.test.headless
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LayerRotationTest {

    @Test
    fun rotationIsALayerPropertyThatChangesWithoutRemeasuring() {
        var degrees by signal(0f)
        headless(widthDp = 200, heightDp = 200, density = 1f) {
                Box(Modifier.size(40.dp).graphicsLayer { rotation = degrees })
            }
            .use { app ->
                app.settle()
                val node = app.root.child(0)
                degrees = 45f
                assertTrue(!app.host.isLayoutRequested, "turning asks for no layout")
                app.settle()
                assertEquals(45f, node.layerRotation)
                assertTrue(
                    node.hasLayerScale,
                    "glass under a rotated node frosts, as under a scaled one",
                )
                degrees = 90f
                app.settle()
                assertEquals(90f, node.layerRotation)
            }
    }
}
