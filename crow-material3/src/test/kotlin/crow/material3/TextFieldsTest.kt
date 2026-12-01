package crow.material3

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import androidx.test.core.app.ApplicationProvider
import crow.color.withAlpha
import crow.motion.FrameClock
import crow.motion.Motion
import crow.runtime.PasswordTransformation
import crow.runtime.TextState
import crow.runtime.Ui
import crow.signals.Reactivity
import crow.signals.Scheduler
import crow.signals.flush
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.style.Interaction
import crow.ui.KeyboardOptions
import crow.ui.KeyboardType
import crow.ui.Text
import crow.ui.node.CrowView
import crow.ui.node.LNode
import crow.ui.node.TextFieldNode
import crow.ui.node.TextNode
import crow.ui.setContent
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Unit and Robolectric tests for Material 3 [TextField] and [OutlinedTextField]: label float
 * geometry, layer-phase animation without re-measure, active indicator and outline thickening on
 * focus, error precedence when focused, disabled non-interactivity, password masking, two-way
 * [crow.signals.Signal] binding, and live theme switching.
 */
@RunWith(RobolectricTestRunner::class)
class TextFieldsTest {
    private class StepClock : FrameClock {
        private val pending = ArrayList<(Long) -> Unit>()
        var now = 0L

        override fun requestFrame(onFrame: (frameTimeNanos: Long) -> Unit) {
            if (!pending.contains(onFrame)) {
                pending.add(onFrame)
            }
        }

        fun frames(n: Int) =
            repeat(n) {
                now += 16_666_667L
                val batch = pending.toList()
                pending.clear()
                for (cb in batch) {
                    cb(now)
                }
            }
    }

    private val clock = StepClock()

    @Before
    fun setUp() {
        Reactivity.scheduler = Scheduler.Manual
        Motion.clock = clock
        Motion.timeScale = 1f
    }

    @After
    fun tearDown() {
        Motion.clock = null
    }

    private inner class Mounted(
        val host: CrowView,
        val root: LNode,
        private val disposeOwner: () -> Unit,
    ) {
        fun settle() {
            flush()
            clock.frames(60)
            flush()
        }

        fun dispose() = disposeOwner()
    }

    private fun mount(density: Float = 1f, content: @Ui () -> Unit): Mounted {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val host = CrowView(context)
        host.resources.displayMetrics.density = density
        val owner = host.setContent { content() }
        flush()
        val root = host.root!!
        val wSpec = View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY)
        val hSpec = View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY)
        host.measure(wSpec, hSpec)
        host.layout(0, 0, 400, 800)
        // Flush `onSizeChanged` signal writes dispatched at the end of `place()`, then settle.
        flush()
        host.measure(wSpec, hSpec)
        host.layout(0, 0, 400, 800)
        flush()
        return Mounted(host, root) { owner.dispose() }
    }

    private fun findFirst(node: LNode, predicate: (LNode) -> Boolean): LNode? {
        if (predicate(node)) return node
        for (i in 0 until node.childCount) {
            findFirst(node.child(i), predicate)?.let {
                return it
            }
        }
        return null
    }

    private fun findTextNode(node: LNode, text: String): TextNode? =
        findFirst(node) { it is TextNode && it.text.toString() == text } as TextNode?

    private fun findParentOfText(node: LNode, text: String): LNode? =
        findFirst(node) { parent ->
            (0 until parent.childCount).any { i ->
                val c = parent.child(i)
                c is TextNode && c.text.toString() == text
            }
        }

    // --- Pure geometry & layer-transform invariant tests -----------------------------------

    @Test
    fun filledLabelTransformsPinLeftEdgeAndAvoidOverlapAtStandardAndLargeFontScale() {
        for (pxPerDp in listOf(1f, 3f)) {
            val containerH = 54f * pxPerDp
            val labelW = 80f * pxPerDp
            // Check both 1.0x font scale (~19 dp line height) and 1.5x font scale (~28 dp line
            // height).
            for (labelDp in listOf(19f, 28f)) {
                val labelH = labelDp * pxPerDp
                for (p in listOf(0f, 0.25f, 0.5f, 0.75f, 1f)) {
                    val s = labelScale(p)
                    val tx = filledLabelTranslationX(s, labelW)
                    // Because graphicsLayer scales about (labelW / 2), visual left edge is tx +
                    // labelW * (1 - s) / 2.
                    val visualLeft = tx + labelW * (1f - s) * 0.5f
                    assertTrue(abs(visualLeft) < 1e-4f, "left edge drifted at p=$p: $visualLeft")
                }

                // Resting (p = 0, s = 1): centered vertically in containerH.
                val restTy =
                    filledLabelTranslationY(0f, containerH, labelH, pxPerDp, singleLine = true)
                assertTrue(abs(restTy - (containerH - labelH) * 0.5f) < 1e-4f)

                // Multi-line resting (p = 0): top edge at 16 dp.
                val multiRestTy =
                    filledLabelTranslationY(
                        0f,
                        containerH * 2f,
                        labelH,
                        pxPerDp,
                        singleLine = false,
                    )
                assertTrue(abs(multiRestTy - 16f * pxPerDp) < 1e-4f)

                // Floating (p = 1, s = 0.75): visual top >= 3 dp and visual bottom <= 27 dp (input
                // text top).
                val floatTy =
                    filledLabelTranslationY(1f, containerH, labelH, pxPerDp, singleLine = true)
                val visualTop = floatTy + labelH * (1f - LABEL_FLOAT_SCALE) * 0.5f
                val visualBottom = visualTop + labelH * LABEL_FLOAT_SCALE
                assertTrue(
                    visualTop >= 3f * pxPerDp - 1e-3f,
                    "visualTop=$visualTop at labelDp=$labelDp",
                )
                assertTrue(
                    visualBottom <= 27f * pxPerDp + 1e-3f,
                    "floating label bottom ($visualBottom) must not overlap input text top (${27f * pxPerDp}) at labelDp=$labelDp",
                )
            }
        }
    }

    @Test
    fun outlinedLabelTransformsShiftOverLeadingIconCenterOnBorderAndComputeNotch() {
        val pxPerDp = 2f
        val containerH = 56f * pxPerDp
        val labelW = 60f * pxPerDp
        val labelH = 20f * pxPerDp
        val leadingW = 48f * pxPerDp

        // Resting with leading icon (p = 0, s = 1): visual left edge == leadingW, visual center Y
        // == 8 dp + containerH / 2.
        val restTx = outlinedLabelTranslationX(0f, 1f, labelW, leadingW, pxPerDp)
        val restTy = outlinedLabelTranslationY(0f, containerH, labelH, pxPerDp, singleLine = true)
        assertTrue(abs(restTx - leadingW) < 1e-4f)
        val restCenterY = labelH * 0.5f + restTy
        assertTrue(abs(restCenterY - (8f * pxPerDp + containerH * 0.5f)) < 1e-4f)

        // Floating with leading icon (p = 1, s = 0.75): visual left edge shifts back to 16 dp,
        // and visual vertical center sits squarely on the top border at y = 8 dp.
        val floatTx = outlinedLabelTranslationX(1f, LABEL_FLOAT_SCALE, labelW, leadingW, pxPerDp)
        val floatVisualLeft = floatTx + labelW * (1f - LABEL_FLOAT_SCALE) * 0.5f
        assertTrue(abs(floatVisualLeft - 16f * pxPerDp) < 1e-4f)

        val floatTy = outlinedLabelTranslationY(1f, containerH, labelH, pxPerDp, singleLine = true)
        val floatCenterY = labelH * 0.5f + floatTy
        assertTrue(abs(floatCenterY - 8f * pxPerDp) < 1e-4f)

        // Notch stays closed at p = 0 and p = 0.2, then opens to scaled width + 8 dp at p = 1.
        assertEquals(0f, outlinedNotchWidthPx(labelW, 0f, pxPerDp))
        assertEquals(0f, outlinedNotchWidthPx(labelW, 0.2f, pxPerDp))
        assertEquals(
            labelW * LABEL_FLOAT_SCALE + 8f * pxPerDp,
            outlinedNotchWidthPx(labelW, 1f, pxPerDp),
        )
    }

    @Test
    fun placeholderAlphaHidesWhileLabelRestsAndAlwaysShowsWithoutLabel() {
        assertEquals(0f, placeholderAlpha(hasLabel = true, progress = 0f))
        assertEquals(0f, placeholderAlpha(hasLabel = true, progress = 0.35f))
        assertTrue(placeholderAlpha(hasLabel = true, progress = 0.7f) in 0.1f..0.9f)
        assertEquals(1f, placeholderAlpha(hasLabel = true, progress = 1f))
        assertEquals(1f, placeholderAlpha(hasLabel = false, progress = 0f))
        assertEquals(1f, placeholderAlpha(hasLabel = false, progress = 1f))
    }

    // --- Robolectric component & label state tests -----------------------------------------

    @Test
    fun filledTextFieldLabelFloatsOnFocusAnimatesInLayerPhaseWithoutRemeasureAndReturnsOnBlur() {
        val scheme = lightColorScheme()
        val state = TextState()
        val interaction = Interaction()
        var containerMeasures = 0

        val mounted = mount {
            MaterialTheme(colorScheme = scheme) {
                TextField(
                    state = state,
                    label = { Text("Name") },
                    placeholder = { Text("Ada Lovelace") },
                    interaction = interaction,
                )
            }
        }
        try {
            val fieldNode = findFirst(mounted.root) { it is TextFieldNode } as TextFieldNode?
            assertNotNull(fieldNode)
            val labelText = findTextNode(mounted.root, "Name")
            assertNotNull(labelText)
            val labelBox = findParentOfText(mounted.root, "Name")!!
            val indicatorClipBox = mounted.root.child(0).child(0).child(1)
            val indicatorBar = indicatorClipBox.child(0)

            // Initial resting state: label at scale 1, centered vertically, onSurfaceVariant color;
            // indicator shifted down by 1 dp (1 px at density 1) in onSurfaceVariant.
            assertEquals(1f, labelBox.layerProperties()[3])
            val restTy = labelBox.layerProperties()[2]
            assertTrue(restTy > 10f, "expected resting label centered in field, got ty=$restTy")
            assertEquals(scheme.onSurfaceVariant, labelText.color)
            assertEquals(1f, indicatorBar.layerProperties()[2])
            assertEquals(scheme.onSurfaceVariant, indicatorBar.background)

            // Attach a size listener to verify animation frames do not re-measure the container.
            mounted.root.child(0).onSizeChanged { _, _ -> containerMeasures++ }
            val measuresBeforeFocus = containerMeasures

            // Focus the field: triggers crow-motion spring animation on the label and style spring
            // on the indicator.
            mounted.host.focus.requestFocus(fieldNode)
            flush()

            // Step 3 frames (~50 ms): label is mid-flight in the layer phase, with zero re-measure.
            clock.frames(3)
            val midProps = labelBox.layerProperties()
            assertTrue(midProps[3] in 0.76f..0.99f, "expected mid-flight scale, got ${midProps[3]}")
            assertTrue(
                midProps[2] < restTy,
                "expected label rising toward top, got ty=${midProps[2]} vs rest=$restTy",
            )
            assertEquals(measuresBeforeFocus, containerMeasures)

            // Step to settle: label at 0.75 scale near the top in primary color; indicator at ty=0
            // (2 dp) in primary.
            mounted.settle()
            val floatProps = labelBox.layerProperties()
            assertEquals(LABEL_FLOAT_SCALE, floatProps[3])
            assertTrue(
                floatProps[2] < restTy * 0.5f,
                "expected floated ty near top, got ${floatProps[2]}",
            )
            assertEquals(scheme.primary, labelText.color)
            assertEquals(0f, indicatorBar.layerProperties()[2])
            assertEquals(scheme.primary, indicatorBar.background)
            assertEquals(measuresBeforeFocus, containerMeasures)

            // Blur while still empty: label returns to resting center and indicator returns to 1
            // dp.
            mounted.host.focus.clearFocus()
            mounted.settle()
            assertEquals(1f, labelBox.layerProperties()[3])
            assertTrue(abs(labelBox.layerProperties()[2] - restTy) < 0.5f)
            assertEquals(scheme.onSurfaceVariant, labelText.color)
            assertEquals(1f, indicatorBar.layerProperties()[2])
            assertEquals(scheme.onSurfaceVariant, indicatorBar.background)
        } finally {
            mounted.dispose()
        }
    }

    @Test
    fun labelStartsFloatedWhenPreFilledAndStaysFloatedAfterBlurWithText() {
        val scheme = lightColorScheme()
        val state = TextState("Ada")
        val interaction = Interaction()

        val mounted = mount {
            MaterialTheme(colorScheme = scheme) {
                TextField(
                    state = state,
                    label = { Text("Username") },
                    interaction = interaction,
                )
            }
        }
        try {
            val fieldNode = findFirst(mounted.root) { it is TextFieldNode } as TextFieldNode
            val labelText = findTextNode(mounted.root, "Username")!!
            val labelBox = findParentOfText(mounted.root, "Username")!!

            // Pre-filled at mount: starts immediately at 0.75 floating scale on frame 0 without
            // animating.
            assertEquals(LABEL_FLOAT_SCALE, labelBox.layerProperties()[3])
            assertEquals(scheme.onSurfaceVariant, labelText.color)

            // Clearing text while unfocused drops the label back to resting scale 1.
            state.setText("")
            mounted.settle()
            assertEquals(1f, labelBox.layerProperties()[3])

            // Focus, type text, then blur: label stays floated (0.75) while its color returns to
            // onSurfaceVariant.
            mounted.host.focus.requestFocus(fieldNode)
            state.commitText("Grace", 1)
            mounted.settle()
            assertEquals(LABEL_FLOAT_SCALE, labelBox.layerProperties()[3])
            assertEquals(scheme.primary, labelText.color)

            mounted.host.focus.clearFocus()
            mounted.settle()
            assertEquals(LABEL_FLOAT_SCALE, labelBox.layerProperties()[3])
            assertEquals(scheme.onSurfaceVariant, labelText.color)
        } finally {
            mounted.dispose()
        }
    }

    @Test
    fun outlinedTextFieldThickensBorderOnFocusKeepsErrorColorWhenFocusedAndDrawsNotch() {
        val scheme = lightColorScheme()
        val state = TextState()
        var isError by signal(false)
        val interaction = Interaction()

        val mounted = mount {
            MaterialTheme(colorScheme = scheme) {
                OutlinedTextField(
                    state = state,
                    label = { Text("Email") },
                    leadingIcon = { Text("@") },
                    trailingIcon = { Text("!") },
                    supportingText = { Text("Required") },
                    isError = isError,
                    interaction = interaction,
                )
            }
        }
        try {
            val fieldNode = findFirst(mounted.root) { it is TextFieldNode } as TextFieldNode
            val outlinedBox = findFirst(mounted.root) { it.borderWidth > 0f }!!
            val labelText = findTextNode(mounted.root, "Email")!!
            val trailingText = findTextNode(mounted.root, "!")!!
            val supportingText = findTextNode(mounted.root, "Required")!!

            // Resting: 1 dp outline border, onSurfaceVariant label/trailing/supporting.
            assertEquals(1f, outlinedBox.borderWidth)
            assertEquals(scheme.outline, outlinedBox.borderColor)
            assertEquals(scheme.onSurfaceVariant, labelText.color)
            assertEquals(scheme.onSurfaceVariant, trailingText.color)
            assertEquals(scheme.onSurfaceVariant, supportingText.color)

            // Focus: border thickens to 2 dp in primary; label turns primary.
            mounted.host.focus.requestFocus(fieldNode)
            mounted.settle()
            assertEquals(2f, outlinedBox.borderWidth)
            assertEquals(scheme.primary, outlinedBox.borderColor)
            assertEquals(scheme.primary, labelText.color)

            // Turn on isError while focused: border stays 2 dp thick AND turns error red
            // (verifying error color wins over focused primary).
            isError = true
            mounted.settle()
            assertEquals(2f, outlinedBox.borderWidth)
            assertEquals(scheme.error, outlinedBox.borderColor)
            assertEquals(scheme.error, labelText.color)
            assertEquals(scheme.error, trailingText.color)
            assertEquals(scheme.error, supportingText.color)

            // Draw while floating to exercise Modifier.drawBehind notched outline path.
            val bitmap = Bitmap.createBitmap(400, 200, Bitmap.Config.ARGB_8888)
            mounted.host.draw(Canvas(bitmap))

            // Blur while isError is still true: border returns to 1 dp while staying error red.
            mounted.host.focus.clearFocus()
            mounted.settle()
            assertEquals(1f, outlinedBox.borderWidth)
            assertEquals(scheme.error, outlinedBox.borderColor)
            assertEquals(scheme.error, labelText.color)
        } finally {
            mounted.dispose()
        }
    }

    @Test
    fun disabledTextFieldIsNotFocusableAndReleasesFocusWhenDisabled() {
        val scheme = lightColorScheme()
        var enabled by signal(true)
        val filledInteraction = Interaction()
        val outlinedInteraction = Interaction()

        val mounted = mount {
            MaterialTheme(colorScheme = scheme) {
                TextField(
                    state = TextState("Locked"),
                    enabled = enabled,
                    label = { Text("FilledLabel") },
                    interaction = filledInteraction,
                )
                OutlinedTextField(
                    state = TextState("ReadOnly"),
                    enabled = false,
                    label = { Text("OutlinedLabel") },
                    interaction = outlinedInteraction,
                )
            }
        }
        try {
            // The initially disabled OutlinedTextField keeps CoreTextField mounted but is skipped
            // by focus traversal.
            val outlinedRoot = mounted.root.child(1)
            val outlinedField = findFirst(outlinedRoot) { it is TextFieldNode } as TextFieldNode
            val filledRoot = mounted.root.child(0)
            val filledField = findFirst(filledRoot) { it is TextFieldNode } as TextFieldNode
            assertTrue(mounted.host.focus.focusEdge(first = false))
            assertEquals(filledField, mounted.host.focus.focused)
            mounted.host.focus.clearFocus()
            assertTrue(outlinedInteraction.has(Interaction.DISABLED))
            val outlinedBox = findFirst(outlinedRoot) { it.borderWidth > 0f }!!
            assertEquals(scheme.onSurface.withAlpha(0.12f), outlinedBox.borderColor)
            assertEquals(
                scheme.onSurface.withAlpha(0.38f),
                findTextNode(outlinedRoot, "OutlinedLabel")!!.color,
            )

            // Focus the enabled Filled TextField, then disable it reactively: focus releases and
            // container/indicator/label switch to disabled tokens while TextFieldNode stays
            // mounted.
            mounted.host.focus.requestFocus(filledField)
            mounted.settle()
            assertEquals(filledField, mounted.host.focus.focused)
            assertTrue(filledInteraction.has(Interaction.FOCUSED))

            enabled = false
            mounted.settle()
            assertNull(mounted.host.focus.focused)
            assertEquals(filledField, findFirst(filledRoot) { it is TextFieldNode })
            assertEquals(outlinedField, findFirst(outlinedRoot) { it is TextFieldNode })
            assertTrue(!mounted.host.focus.focusEdge(first = true))
            assertNull(mounted.host.focus.focused)
            assertTrue(filledInteraction.has(Interaction.DISABLED))
            assertTrue(!filledInteraction.has(Interaction.FOCUSED))

            val filledContainer = filledRoot.child(0)
            val indicatorBar = filledContainer.child(1).child(0)
            assertEquals(scheme.onSurface.withAlpha(0.04f), filledContainer.background)
            assertEquals(scheme.onSurface.withAlpha(0.38f), indicatorBar.background)
            assertEquals(1f, indicatorBar.layerProperties()[2])
            assertEquals(
                scheme.onSurface.withAlpha(0.38f),
                findTextNode(filledRoot, "FilledLabel")!!.color,
            )
            assertEquals(
                scheme.onSurface.withAlpha(0.38f),
                findTextNode(filledRoot, "Locked")!!.color,
            )
        } finally {
            mounted.dispose()
        }
    }

    @Test
    fun passwordMaskingSignalBindingAndLiveThemeSwitch() {
        val scheme = lightColorScheme()
        val name = signal("")
        val password = TextState("secret")

        val mounted = mount {
            MaterialTheme(colorScheme = scheme) {
                TextField(
                    value = name,
                    label = { Text("Name") },
                    placeholder = { Text("Enter name") },
                    prefix = { Text("$") },
                    suffix = { Text("USD") },
                )
                OutlinedTextField(
                    state = password,
                    label = { Text("Password") },
                    outputTransformation = PasswordTransformation,
                    keyboardOptions = KeyboardOptions(type = KeyboardType.Password),
                    supportingText = { Text("At least 6 characters") },
                )
            }
        }
        try {
            val filledRoot = mounted.root.child(0)
            val outlinedRoot = mounted.root.child(1)
            val nameField = findFirst(filledRoot) { it is TextFieldNode } as TextFieldNode
            val pwField = findFirst(outlinedRoot) { it is TextFieldNode } as TextFieldNode
            val nameLabelBox = findParentOfText(filledRoot, "Name")!!

            // Password field masks its display text with bullets while keeping raw state intact.
            assertEquals("secret", password.text)
            assertEquals("\u2022\u2022\u2022\u2022\u2022\u2022", pwField.textNode.text.toString())

            // Writing the Signal<String> updates the field and floats the label.
            assertEquals(1f, nameLabelBox.layerProperties()[3])
            name.value = "Ada"
            mounted.settle()
            assertEquals("Ada", nameField.textNode.text.toString())
            assertEquals(LABEL_FLOAT_SCALE, nameLabelBox.layerProperties()[3])

            // Typing into the field writes back to the Signal<String>.
            nameField.state!!.commitText("!", 1)
            mounted.settle()
            assertEquals("Ada!", name.value)

            // Live light -> dark theme switch recolors containers, borders, indicators and texts in
            // place.
            val dark = darkColorScheme()
            scheme.applyFrom(dark)
            mounted.settle()

            val filledContainer = filledRoot.child(0)
            val indicatorBar = filledContainer.child(1).child(0)
            val outlinedBox = findFirst(outlinedRoot) { it.borderWidth > 0f }!!

            assertEquals(dark.surfaceContainerHighest, filledContainer.background)
            assertEquals(dark.onSurfaceVariant, indicatorBar.background)
            assertEquals(dark.outline, outlinedBox.borderColor)
            assertEquals(dark.onSurface, nameField.textNode.color)
            assertEquals(dark.onSurfaceVariant, findTextNode(filledRoot, "Name")!!.color)
            assertEquals(dark.onSurfaceVariant, findTextNode(filledRoot, "Enter name")!!.color)
            assertEquals(
                dark.onSurfaceVariant,
                findTextNode(outlinedRoot, "At least 6 characters")!!.color,
            )
        } finally {
            mounted.dispose()
        }
    }
}
