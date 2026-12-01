package crow.material3

import android.view.View
import androidx.test.core.app.ApplicationProvider
import crow.color.withAlpha
import crow.runtime.Ui
import crow.signals.Reactivity
import crow.signals.Scheduler
import crow.signals.flush
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.style.Interaction
import crow.ui.LocalContentColor
import crow.ui.LocalTextStyle
import crow.ui.Modifier
import crow.ui.Text
import crow.ui.TextStyle
import crow.ui.fillMaxWidth
import crow.ui.node.CrowView
import crow.ui.node.LNode
import crow.ui.setContent
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Robolectric tests for Material 3 cards ([Card], [ElevatedCard], [OutlinedCard]) and chips
 * ([AssistChip], [FilterChip], [InputChip]): styles, elevation changes on press/disable, asymmetric
 * chip padding, `ToggleBase` selection semantics, and live theme switching.
 */
@RunWith(RobolectricTestRunner::class)
class CardsChipsTest {
    @Before
    fun manualScheduler() {
        Reactivity.scheduler = Scheduler.Manual
    }

    private fun mount(density: Float = 1f, content: @Ui () -> Unit): Pair<LNode, () -> Unit> {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val host = CrowView(context)
        host.resources.displayMetrics.density = density
        val owner = host.setContent { content() }
        flush()
        val root = host.root!!
        host.measure(
            View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY),
        )
        host.layout(0, 0, 400, 800)
        return root to { owner.dispose() }
    }

    @Test
    fun staticCardsApplyColorsBordersElevationsAndFollowThemeSwitch() {
        val scheme = lightColorScheme()
        val (root, dispose) =
            mount {
                MaterialTheme(colorScheme = scheme) {
                    Card(Modifier.fillMaxWidth()) { Text("Filled") }
                    ElevatedCard(Modifier.fillMaxWidth()) { Text("Elevated") }
                    OutlinedCard(Modifier.fillMaxWidth()) { Text("Outlined") }
                }
            }
        try {
            val filled = root.child(0)
            val elevated = root.child(1)
            val outlined = root.child(2)

            assertEquals(scheme.surfaceContainerHighest, filled.background)
            assertEquals(0f, filled.elevationPx)
            assertEquals(scheme.surfaceContainerLow, elevated.background)
            assertEquals(1f, elevated.elevationPx)
            assertEquals(scheme.surface, outlined.background)
            assertEquals(1f, outlined.borderWidth)
            assertEquals(scheme.outlineVariant, outlined.borderColor)
            assertEquals(0f, outlined.elevationPx)

            val dark = darkColorScheme()
            scheme.applyFrom(dark)
            flush()

            assertEquals(dark.surfaceContainerHighest, filled.background)
            assertEquals(dark.surfaceContainerLow, elevated.background)
            assertEquals(dark.surface, outlined.background)
            assertEquals(dark.outlineVariant, outlined.borderColor)
        } finally {
            dispose()
        }
    }

    @Test
    fun clickableCardsRaiseElevationOnPressAndBlockClicksWhenDisabled() {
        val scheme = lightColorScheme()
        var enabled by signal(true)
        var taps = 0
        val elevatedInteraction = Interaction()
        val outlinedInteraction = Interaction()

        val (root, dispose) =
            mount {
                MaterialTheme(colorScheme = scheme) {
                    ElevatedCard(
                        onClick = { taps++ },
                        enabled = enabled,
                        interaction = elevatedInteraction,
                    ) {
                        Text("Elevated")
                    }
                    OutlinedCard(
                        onClick = { taps++ },
                        enabled = enabled,
                        interaction = outlinedInteraction,
                    ) {
                        Text("Outlined")
                    }
                }
            }
        try {
            val elevated = root.child(0)
            val outlined = root.child(1)

            assertEquals(LNode.ROLE_BUTTON, elevated.role)
            assertEquals(1f, elevated.elevationPx)
            assertEquals(0f, outlined.elevationPx)

            // Pressing raises elevation via state blocks: 1 -> 3 dp (elevated), 0 -> 1 dp
            // (outlined).
            elevatedInteraction.set(Interaction.PRESSED, true)
            outlinedInteraction.set(Interaction.PRESSED, true)
            flush()
            assertEquals(3f, elevated.elevationPx)
            assertEquals(1f, outlined.elevationPx)

            // Releasing returns to resting elevation.
            elevatedInteraction.set(Interaction.PRESSED, false)
            outlinedInteraction.set(Interaction.PRESSED, false)
            flush()
            assertEquals(1f, elevated.elevationPx)
            assertEquals(0f, outlined.elevationPx)

            elevated.onClick!!.invoke()
            assertEquals(1, taps)

            // Disabling clears elevation to 0 dp and blocks clicks.
            enabled = false
            flush()
            assertEquals(0f, elevated.elevationPx)
            assertEquals(scheme.onSurface.withAlpha(0.12f), elevated.background)
            assertEquals(scheme.outline.withAlpha(0.12f), outlined.borderColor)
            elevated.onClick!!.invoke()
            assertEquals(1, taps)
        } finally {
            dispose()
        }
    }

    @Test
    fun assistChipHeightPaddingAndLeadingIconColor() {
        val scheme = lightColorScheme()
        var enabled by signal(true)
        var taps = 0
        var leadingColorRead: Int? = null

        val (root, dispose) =
            mount {
                MaterialTheme(colorScheme = scheme) {
                    AssistChip(
                        onClick = { taps++ },
                        label = { Text("Plain") },
                    )
                    AssistChip(
                        onClick = { taps++ },
                        label = { Text("Icon") },
                        enabled = enabled,
                        leadingIcon = {
                            leadingColorRead = LocalContentColor.current?.value
                            Text("★")
                        },
                    )
                }
            }
        try {
            val plainChip = root.child(0)
            val iconChip = root.child(1)

            // Both chips are 32 dp tall with 8 dp horizontal style padding.
            assertEquals(32, plainChip.measuredHeight)
            assertEquals(32, iconChip.measuredHeight)
            assertEquals(8, plainChip.paddingLeft)
            assertEquals(8, plainChip.paddingRight)

            // Plain chip adds 8 dp on both sides (total 16 dp); icon chip adds 0 dp start, 8 dp
            // end,
            // with 8 dp gap on the leading icon slot (no extra spacing around region anchors).
            // Asymmetric logical padding resolves in the layout chain, so verify the laid-out
            // insets.
            val plainRow = plainChip.child(0)
            val iconRow = iconChip.child(0)
            assertEquals(8, plainRow.paddingLeft)
            assertEquals(8, plainRow.paddingRight)
            val iconSlot = iconRow.child(0)
            val iconLabel = iconRow.child(1)
            assertEquals(0, iconSlot.x)
            assertEquals(8, iconRow.measuredWidth - (iconLabel.x + iconLabel.measuredWidth))
            val leadingGlyph = iconSlot.child(0)
            assertEquals(0, leadingGlyph.x)
            assertEquals(8, iconSlot.measuredWidth - (leadingGlyph.x + leadingGlyph.measuredWidth))

            // Leading icon receives primary color.
            assertEquals(scheme.primary, leadingColorRead)

            // Click works while enabled, blocked while disabled.
            iconChip.onClick!!.invoke()
            assertEquals(1, taps)
            enabled = false
            flush()
            iconChip.onClick!!.invoke()
            assertEquals(1, taps)
        } finally {
            dispose()
        }
    }

    @Test
    fun filterAndInputChipsToggleSelectionSemanticsAndProvideLabelLarge() {
        val scheme = lightColorScheme()
        var filterSelected by signal(false)
        var inputSelected by signal(true)
        var capturedFilterStyle: TextStyle? = null
        var capturedInputStyle: TextStyle? = null

        val (root, dispose) =
            mount {
                MaterialTheme(colorScheme = scheme) {
                    FilterChip(
                        selected = filterSelected,
                        onClick = { filterSelected = !filterSelected },
                        label = {
                            capturedFilterStyle = LocalTextStyle.current
                            Text("Photos")
                        },
                    )
                    InputChip(
                        selected = inputSelected,
                        onClick = { inputSelected = !inputSelected },
                        label = {
                            capturedInputStyle = LocalTextStyle.current
                            Text("Kotlin")
                        },
                        trailingIcon = { Text("×") },
                    )
                }
            }
        try {
            val filterNode = root.child(0)
            val inputNode = root.child(1)

            assertEquals(32, filterNode.measuredHeight)
            assertEquals(32, inputNode.measuredHeight)
            assertEquals(LNode.ROLE_CHECKBOX, filterNode.role)
            assertEquals(LNode.ROLE_CHECKBOX, inputNode.role)

            // Initial states: filter unselected (outlined), input selected (secondaryContainer, no
            // border).
            assertEquals(LNode.UNCHECKED, filterNode.checked)
            assertEquals(0, filterNode.background)
            assertEquals(scheme.outline, filterNode.borderColor)

            assertEquals(LNode.CHECKED, inputNode.checked)
            assertEquals(scheme.secondaryContainer, inputNode.background)
            assertEquals(0, inputNode.borderColor)

            // Trailing icon on InputChip keeps end padding at 8 dp (0 extra), start at 16 dp (8
            // extra).
            // Asymmetric logical padding resolves in the layout chain, so verify the laid-out
            // insets.
            val inputRow = inputNode.child(0)
            val inputLabel = inputRow.child(0)
            val trailingSlot = inputRow.child(1)
            assertEquals(8, inputLabel.x)
            assertEquals(0, inputRow.measuredWidth - (trailingSlot.x + trailingSlot.measuredWidth))

            // Both ToggleBase-backed chips provide labelLarge typography.
            val labelLarge = Typography().labelLarge
            assertEquals(labelLarge, capturedFilterStyle)
            assertEquals(labelLarge, capturedInputStyle)

            // Tapping FilterChip selects it and switches container/border via selected { }.
            assertNotNull(filterNode.onClick)
            filterNode.onClick!!.invoke()
            flush()
            assertTrue(filterSelected)
            assertEquals(LNode.CHECKED, filterNode.checked)
            assertEquals(scheme.secondaryContainer, filterNode.background)
            assertEquals(0, filterNode.borderColor)

            // Tapping InputChip deselects it and restores the outline.
            inputNode.onClick!!.invoke()
            flush()
            assertEquals(LNode.UNCHECKED, inputNode.checked)
            assertEquals(0, inputNode.background)
            assertEquals(scheme.outline, inputNode.borderColor)
        } finally {
            dispose()
        }
    }
}
