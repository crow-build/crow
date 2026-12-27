package crow.style

import android.util.DisplayMetrics
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.core.app.ApplicationProvider
import crow.signals.flush
import crow.signals.getValue
import crow.signals.root
import crow.signals.setValue
import crow.signals.signal
import crow.ui.Box
import crow.ui.Modifier
import crow.ui.ToggleBase
import crow.ui.UiEnv
import crow.ui.dp
import crow.ui.node.LNode
import crow.ui.node.ensureAccessibilityId
import crow.ui.node.notifyFocused
import crow.ui.semantics
import crow.ui.size
import crow.ui.test.headless
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Unstyled toggles: role, checked state and the selected interaction state follow the caller's
 * state.
 */
@RunWith(RobolectricTestRunner::class)
class ToggleTest {
    @Test
    fun aToggleReportsItsRoleAndCheckedStateAndDrivesSelected() {
        var checked by signal(false)
        var enabled by signal(true)
        val interaction = Interaction()
        headless(widthDp = 200, heightDp = 100, density = 1f) {
                ToggleBase(
                    checked = checked,
                    onCheckedChange = { checked = it },
                    modifier = Modifier.size(60.dp),
                    enabled = enabled,
                    interaction = interaction,
                    role = LNode.ROLE_SWITCH,
                )
            }
            .use { app ->
                app.settle()
                val node = app.root.child(0)
                assertEquals(LNode.ROLE_SWITCH, node.role)
                assertEquals(LNode.UNCHECKED, node.checked)
                assertFalse(interaction.has(Interaction.SELECTED))

                app.tap(30f, 30f) // a tap: the caller's state flips, and the node follows it
                app.settle()
                assertTrue(checked)
                assertEquals(LNode.CHECKED, node.checked)
                assertTrue(interaction.has(Interaction.SELECTED))

                enabled = false
                app.settle()
                app.tap(30f, 30f) // disabled: no change
                app.settle()
                assertTrue(checked)
            }
    }

    @Test
    fun semanticsCheckedAndSelectedSupportStaticAndLiveValues() {
        var liveChecked by signal<Boolean?>(false)
        var liveSelected by signal(false)
        headless(widthDp = 200, heightDp = 200, density = 1f) {
                Box(
                    Modifier.size(40.dp).semantics {
                        contentDescription = "s-checked"
                        checked = true
                    }
                )
                Box(
                    Modifier.size(40.dp).semantics {
                        contentDescription = "s-null"
                        checked = null
                    }
                )
                Box(
                    Modifier.size(40.dp).semantics {
                        contentDescription = "d-checked"
                        checked { liveChecked }
                    }
                )
                Box(
                    Modifier.size(40.dp).semantics {
                        contentDescription = "s-sel"
                        selected = true
                    }
                )
                Box(
                    Modifier.size(40.dp).semantics {
                        contentDescription = "d-sel"
                        selected { liveSelected }
                    }
                )
            }
            .use { app ->
                app.settle()
                val staticChecked = app.root.child(0)
                val staticNotCheckable = app.root.child(1)
                val dynamicChecked = app.root.child(2)
                val staticSel = app.root.child(3)
                val dynamicSel = app.root.child(4)

                val provider = app.host.accessibilityNodeProvider
                fun infoOf(n: LNode): AccessibilityNodeInfo =
                    checkNotNull(provider.createAccessibilityNodeInfo(n.ensureAccessibilityId()))

                assertEquals(LNode.CHECKED, staticChecked.checked)
                assertTrue(infoOf(staticChecked).isCheckable)
                @Suppress("DEPRECATION") assertTrue(infoOf(staticChecked).isChecked)

                assertEquals(LNode.NOT_CHECKABLE, staticNotCheckable.checked)
                assertFalse(infoOf(staticNotCheckable).isCheckable)

                assertEquals(LNode.UNCHECKED, dynamicChecked.checked)
                assertTrue(infoOf(dynamicChecked).isCheckable)
                @Suppress("DEPRECATION") assertFalse(infoOf(dynamicChecked).isChecked)

                liveChecked = true
                app.settle()
                assertEquals(LNode.CHECKED, dynamicChecked.checked)
                @Suppress("DEPRECATION") assertTrue(infoOf(dynamicChecked).isChecked)

                liveChecked = null
                app.settle()
                assertEquals(LNode.NOT_CHECKABLE, dynamicChecked.checked)
                assertFalse(infoOf(dynamicChecked).isCheckable)

                assertTrue(staticSel.selected)
                assertTrue(infoOf(staticSel).isSelected)
                assertEquals(LNode.NOT_CHECKABLE, staticSel.checked)

                assertFalse(dynamicSel.selected)
                assertFalse(infoOf(dynamicSel).isSelected)

                liveSelected = true
                app.settle()
                assertTrue(dynamicSel.selected)
                assertTrue(infoOf(dynamicSel).isSelected)
            }
    }
}

@RunWith(RobolectricTestRunner::class)
class SemanticsAndFocusTest {
    @Test
    fun focusReachesTheInteractionAndKeyboardFocusIsVisible() {
        val interaction = Interaction()
        val node = LNode(LNode.BOX)
        crow.ui.feedInteraction(node, interaction)
        node.notifyFocused(focused = true, visible = false) // a tap
        assertTrue(interaction.has(Interaction.FOCUSED))
        assertFalse(interaction.has(Interaction.FOCUS_VISIBLE))
        node.notifyFocused(focused = true, visible = true) // Tab or the IME's next action
        assertTrue(interaction.has(Interaction.FOCUS_VISIBLE))
        node.notifyFocused(focused = false, visible = false)
        assertFalse(
            interaction.has(Interaction.FOCUSED) || interaction.has(Interaction.FOCUS_VISIBLE)
        )
    }

    @Test
    fun selectedAndCheckedAreSeparateSemantics() {
        val tab =
            LNode(LNode.BOX).apply {
                role = LNode.ROLE_TAB
                selected = true
            }
        assertTrue(tab.selected)
        assertEquals(LNode.NOT_CHECKABLE, tab.checked) // a tab is selected, never checked
    }

    @Test
    fun rangeSemanticsFollowTheirValue() = root { dispose ->
        crow.signals.Reactivity.scheduler = crow.signals.Scheduler.Manual
        val progress = signal(0.25f)
        val node = LNode(LNode.BOX)
        crow.ui
            .RangeModifier(Modifier, 0f, 1f, 0f, null) { progress.value }
            .applyTo(
                node,
                UiEnv(
                    DisplayMetrics().apply { density = 1f },
                    ApplicationProvider.getApplicationContext(),
                ),
            )
        flush()
        assertEquals(LNode.ROLE_PROGRESS, node.role)
        assertEquals(listOf(0.25f, 0f, 1f), node.rangeInfo?.toList())
        progress.value = 0.75f
        flush()
        assertEquals(0.75f, node.rangeInfo?.get(0))
        dispose()
    }
}
