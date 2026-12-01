package crow.ui.node

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.inputmethod.EditorInfo
import androidx.test.core.app.ApplicationProvider
import crow.runtime.GroupingTransformation
import crow.runtime.PasswordTransformation
import crow.runtime.TextRange
import crow.runtime.TextState
import crow.ui.TextStyle
import crow.ui.UiEnv
import kotlin.math.roundToInt
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Robolectric tests for [TextFieldNode]'s placeholder visibility and
 * [crow.runtime.OutputTransformation] integration (display text, caret positioning, tap-to-caret
 * offset mapping, selection/composition drawing, and IME original-text isolation).
 */
@RunWith(RobolectricTestRunner::class)
class TextFieldOutputTest {
    private fun env(): UiEnv {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        return UiEnv(context.resources.displayMetrics, context)
    }

    private fun layout(node: LNode, maxWidth: Int = 400, maxHeight: Int = 100) {
        node.measure(maxWidth, maxHeight)
        node.place()
    }

    @Test
    fun placeholderShowsWhileEmptyAndHidesWhenTextIsEntered() {
        val e = env()
        val style = e.textStyle(TextStyle(fontSizeSp = 16f))
        val state = TextState()
        val field =
            TextFieldNode(style).apply {
                this.state = state
            }
        val placeholderBox =
            LNode(LNode.BOX).apply {
                width = 120
                height = 24
            }
        field.placeholderNode = placeholderBox

        assertFalse(placeholderBox.isHidden)
        assertTrue(placeholderBox.isInert)
        layout(field)
        assertEquals(120, placeholderBox.measuredWidth)
        assertEquals(24, placeholderBox.measuredHeight)
        // Inert placeholder never steals hit-testing inside the field.
        assertNull(field.hitTest(5, 5))

        // Typing hides the placeholder.
        state.commitText("A", 1)
        field.stateChanged()
        assertTrue(placeholderBox.isHidden)
        layout(field)
        assertEquals(0, placeholderBox.measuredWidth)

        // Clearing the text reveals the placeholder again.
        state.setText("")
        field.stateChanged()
        assertFalse(placeholderBox.isHidden)
        layout(field)
        assertEquals(120, placeholderBox.measuredWidth)
    }

    @Test
    fun passwordTransformationDrawsBulletsWhileImeAndStateSeeOriginalText() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val host = CrowView(context)
        val e = env()
        val state = TextState("secret", TextRange(2, 5))
        val field =
            TextFieldNode(e.textStyle(TextStyle(fontSizeSp = 16f))).apply {
                outputTransformation = PasswordTransformation
                this.state = state
            }
        host.root = field
        host.focus.requestFocus(field)

        assertEquals("secret", state.text)
        assertEquals("\u2022\u2022\u2022\u2022\u2022\u2022", field.textNode.text.toString())

        val info = EditorInfo()
        val ic = host.onCreateInputConnection(info)!!
        assertEquals(2, info.initialSelStart)
        assertEquals(5, info.initialSelEnd)
        assertEquals("se", ic.getTextBeforeCursor(10, 0).toString())
        assertEquals("cre", ic.getSelectedText(0).toString())
        assertEquals("t", ic.getTextAfterCursor(10, 0).toString())
        assertEquals("secret", ic.getExtractedText(null, 0).text.toString())

        ic.commitText("!", 1)
        field.stateChanged()
        assertEquals("se!t", state.text)
        assertEquals("\u2022\u2022\u2022\u2022", field.textNode.text.toString())
    }

    @Test
    fun groupingTransformationMapsCaretBoundsSelectionAndTapToCaret() {
        val e = env()
        val state = TextState("4155550199")
        val field =
            TextFieldNode(e.textStyle(TextStyle(fontSizeSp = 16f))).apply {
                width = LNode.FILL
                outputTransformation = GroupingTransformation(3, 3, 4)
                this.state = state
                isFocused = true
            }
        layout(field)

        assertEquals("4155550199", state.text)
        assertEquals("415 555 0199", field.textNode.text.toString())

        // Original offset 4 (after "4155") maps to transformed offset 5 (after "415 5").
        state.setSelection(4, 4)
        field.stateChanged()
        layout(field)
        val bounds = IntArray(3)
        field.caretBounds(bounds)
        assertEquals(field.textNode.caretX(5).toInt(), bounds[0])

        // Tap-to-caret maps TextNode's transformed offset back through OffsetMapping to original
        // coordinates.
        for (tapX in
            listOf(
                0,
                field.textNode.caretX(5).roundToInt(),
                field.textNode.caretX(9).roundToInt(),
                300,
            )) {
            val transformedHit = field.textNode.offsetAt(tapX.toFloat(), 5f)
            assertEquals(
                field.offsetMapping.transformedToOriginal(transformedHit),
                field.offsetAt(tapX, 5),
            )
        }
        // Tapping past the end of the transformed text ("415 555 0199", len 12) maps to original
        // length 10, not 12.
        assertEquals(10, field.offsetAt(300, 5))

        // Selection and composition drawing map through offsetMapping without error.
        val bitmap = Bitmap.createBitmap(400, 100, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        state.setSelection(3, 7)
        state.setComposingRegion(6, 10)
        field.stateChanged()
        layout(field)
        field.draw(canvas, 0f, 0f)
    }
}
