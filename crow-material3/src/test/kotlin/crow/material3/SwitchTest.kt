package crow.material3

import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.ui.Box
import crow.ui.Modifier
import crow.ui.dp
import crow.ui.node.LNode
import crow.ui.padding
import crow.ui.test.headless
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class SwitchTest {

    private fun findSwitchNode(root: LNode): LNode {
        fun walk(n: LNode): LNode? {
            if (n.role == LNode.ROLE_SWITCH) return n
            for (i in 0 until n.childCount) walk(n.child(i))?.let {
                return it
            }
            return null
        }
        return checkNotNull(walk(root)) { "Expected ROLE_SWITCH node" }
    }

    @Test
    fun uncheckedTrackUsesSurfaceContainerHighestAndCheckedUsesPrimary() {
        var checked by signal(false)
        // Use distinct colors for surfaceVariant vs surfaceContainerHighest so a mix-up fails.
        val scheme =
            lightColorScheme(
                surfaceVariant = 0xFF112233.toInt(),
                surfaceContainerHighest = 0xFF445566.toInt(),
            )
        headless(widthDp = 160, heightDp = 100, density = 1f) {
                MaterialTheme(colorScheme = scheme) {
                    Box(Modifier.padding(16.dp)) {
                        Switch(checked = checked, onCheckedChange = { checked = it })
                    }
                }
            }
            .use { app ->
                app.settle()
                val sw = findSwitchNode(app.root)
                assertEquals(
                    scheme.surfaceContainerHighest,
                    sw.background,
                    "Unchecked Switch track must use surfaceContainerHighest (M3 1.2+), not surfaceVariant",
                )
                assertEquals(LNode.UNCHECKED, sw.checked)

                // Tap to toggle on.
                val bounds = app.findAll { it.role == LNode.ROLE_SWITCH }.single()
                app.tap(bounds.centerX, bounds.centerY)
                app.settle()
                assertTrue(checked)
                assertEquals(LNode.CHECKED, sw.checked)
                assertEquals(scheme.primary, sw.background)
            }
    }

    @Test
    fun disabledSwitchIgnoresTapsAndReportsDisabledSemantics() {
        var checked by signal(false)
        var calls = 0
        headless(widthDp = 160, heightDp = 100, density = 1f) {
                MaterialTheme {
                    Box(Modifier.padding(16.dp)) {
                        Switch(
                            checked = checked,
                            onCheckedChange = {
                                calls++
                                checked = it
                            },
                            enabled = false,
                        )
                    }
                }
            }
            .use { app ->
                app.settle()
                val sw = findSwitchNode(app.root)
                assertFalse(sw.isEnabled)
                val bounds = app.findAll { it.role == LNode.ROLE_SWITCH }.single()
                app.tap(bounds.centerX, bounds.centerY)
                app.settle()
                assertFalse(checked)
                assertEquals(0, calls)
            }
    }
}
