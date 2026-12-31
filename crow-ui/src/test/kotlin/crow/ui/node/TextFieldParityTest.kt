package crow.ui.node

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.text.InputType
import android.view.KeyEvent
import android.view.inputmethod.EditorInfo
import android.widget.PopupMenu
import androidx.test.core.app.ApplicationProvider
import crow.runtime.GroupingTransformation
import crow.runtime.LayoutDirection
import crow.runtime.PasswordTransformation
import crow.runtime.TextState
import crow.signals.derived
import crow.signals.flush
import crow.signals.signal
import crow.ui.Column
import crow.ui.FontWeight
import crow.ui.KeyboardOptions
import crow.ui.KeyboardType
import crow.ui.LocalContentColor
import crow.ui.LocalTextStyle
import crow.ui.Text
import crow.ui.TextAlign
import crow.ui.TextField
import crow.ui.TextStyle
import crow.ui.Unspecified
import crow.ui.test.headless
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Robolectric tests for `TextField` parity with `Text`:
 * - default `LocalTextStyle` on both `TextState` and `Signal<String>` overloads,
 * - draw-phase `LocalContentColor` binding and live muted placeholder color across theme switches
 *   without layout or remount,
 * - style color precedence and explicit placeholder overrides,
 * - password fields (`PasswordTransformation` or `KeyboardType.Password`) disabling copy and cut in
 *   the clipboard menu, keyboard shortcuts, and IME context-menu actions while keeping paste.
 */
@RunWith(RobolectricTestRunner::class)
class TextFieldParityTest {
    private val lightInk = 0xFF1D1B20.toInt()
    private val darkInk = 0xFFE6E0E9.toInt()
    private val red = 0xFFD32F2F.toInt()
    private val green = 0xFF388E3C.toInt()
    private val blue = 0xFF1976D2.toInt()

    private fun expectedMuted(color: Int): Int {
        val alpha = ((color ushr 24) * 0x88 + 127) / 255
        return (alpha shl 24) or (color and 0x00FFFFFF)
    }

    private fun collectFields(root: LNode): List<TextFieldNode> {
        val out = ArrayList<TextFieldNode>()
        fun walk(n: LNode) {
            if (n is TextFieldNode) out += n
            for (i in 0 until n.childCount) walk(n.child(i))
        }
        walk(root)
        return out
    }

    private fun firstTextIn(node: LNode): TextNode {
        fun walk(n: LNode): TextNode? {
            if (n is TextNode) return n
            for (i in 0 until n.childCount) walk(n.child(i))?.let {
                return it
            }
            return null
        }
        return checkNotNull(walk(node)) { "No TextNode found under $node" }
    }

    /** What the keyboard is told about a field: its input type and options. */
    private fun keyboardFor(
        options: KeyboardOptions,
        masked: Boolean = false,
    ): EditorInfo {
        val info = EditorInfo()
        headless(widthDp = 200, heightDp = 100, density = 1f) {
                TextField(
                    TextState("4111"),
                    keyboardOptions = options,
                    outputTransformation = if (masked) PasswordTransformation else null,
                )
            }
            .use { app ->
                app.settle()
                app.tap(20f, 10f)
                app.settle()
                checkNotNull(app.host.onCreateInputConnection(info)).closeConnection()
            }
        return info
    }

    @Test
    fun theKeyboardMayNotLearnWhatAFieldKeepsToItself() {
        val flag = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
        assertEquals(0, keyboardFor(KeyboardOptions()).imeOptions and flag)
        assertEquals(flag, keyboardFor(KeyboardOptions(learning = false)).imeOptions and flag)
        assertEquals(
            flag,
            keyboardFor(KeyboardOptions(type = KeyboardType.Password)).imeOptions and flag,
        )
        assertEquals(flag, keyboardFor(KeyboardOptions(), masked = true).imeOptions and flag)
    }

    @Test
    fun aMaskedFieldIsAPasswordToTheKeyboard() {
        val text = keyboardFor(KeyboardOptions(), masked = true).inputType
        assertEquals(InputType.TYPE_TEXT_VARIATION_PASSWORD, text and InputType.TYPE_MASK_VARIATION)
        assertEquals(0, text and InputType.TYPE_TEXT_FLAG_AUTO_CORRECT, "no suggestions")
        assertEquals(
            InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD,
            keyboardFor(KeyboardOptions(type = KeyboardType.Number), masked = true).inputType,
        )
    }

    @Test
    fun defaultsToLocalTextStyleOnBothOverloads() {
        val state = TextState("Ada")
        val value = signal("")
        val customStyle = TextStyle(fontSizeSp = 20f, fontWeight = FontWeight.Bold)
        headless {
            LocalTextStyle(customStyle) {
                Column {
                    TextField(state, placeholder = { Text("State hint") })
                    TextField(value, placeholder = { Text("Signal hint") })
                }
            }
        }
            .use { app ->
                app.settle()
                val fields = collectFields(app.root)
                assertEquals(2, fields.size)
                val expectedPx =
                    android.util.TypedValue.applyDimension(
                        android.util.TypedValue.COMPLEX_UNIT_SP,
                        20f,
                        app.host.resources.displayMetrics,
                    )
                for (field in fields) {
                    assertEquals(expectedPx, field.textNode.style.sizePx)
                    assertEquals(FontWeight.Bold.weight, field.textNode.style.weight)
                    val placeholderText = firstTextIn(checkNotNull(field.placeholderNode))
                    assertEquals(expectedPx, placeholderText.style.sizePx)
                    assertEquals(FontWeight.Bold.weight, placeholderText.style.weight)
                }
            }
    }

    @Test
    fun themeSwitchRecolorsFieldAndPlaceholderWithoutRemount() {
        val dark = signal(false)
        val state = TextState("")
        val value = signal("Filled")
        headless {
            val contentColor = derived { if (dark.value) darkInk else lightInk }
            LocalContentColor(contentColor) {
                LocalTextStyle(TextStyle(fontSizeSp = 16f)) {
                    Column {
                        TextField(state, placeholder = { Text("Name") })
                        TextField(value, placeholder = { Text("Bio") })
                    }
                }
            }
        }
            .use { app ->
                app.settle()
                val fieldsBefore = collectFields(app.root)
                assertEquals(2, fieldsBefore.size)
                val emptyField = fieldsBefore[0]
                val filledField = fieldsBefore[1]
                val emptyPlaceholder = firstTextIn(checkNotNull(emptyField.placeholderNode))
                val filledPlaceholder = firstTextIn(checkNotNull(filledField.placeholderNode))

                // Focus the first field so we can verify focus survives a theme switch.
                app.host.focus.requestFocus(emptyField)
                app.frame(0)
                assertTrue(emptyField.isFocused)
                assertFalse(app.host.isLayoutRequested)

                assertEquals(lightInk, emptyField.textNode.color)
                assertEquals(expectedMuted(lightInk), emptyPlaceholder.color)
                assertEquals(lightInk, filledField.textNode.color)
                assertEquals(expectedMuted(lightInk), filledPlaceholder.color)

                // Switch to dark theme: draw-phase only, no layout request, no remount.
                dark.value = true
                flush()
                assertFalse(app.host.isLayoutRequested, "Theme switch must not trigger layout")
                assertTrue(app.host.hasPendingFrame, "Theme switch must request a redraw")

                val fieldsAfter = collectFields(app.root)
                assertSame(emptyField, fieldsAfter[0])
                assertSame(filledField, fieldsAfter[1])
                assertSame(
                    emptyPlaceholder,
                    firstTextIn(checkNotNull(fieldsAfter[0].placeholderNode)),
                )
                assertSame(
                    filledPlaceholder,
                    firstTextIn(checkNotNull(fieldsAfter[1].placeholderNode)),
                )
                assertTrue(emptyField.isFocused, "Focus must survive a theme switch")

                assertEquals(darkInk, emptyField.textNode.color)
                assertEquals(expectedMuted(darkInk), emptyPlaceholder.color)
                assertEquals(darkInk, filledField.textNode.color)
                assertEquals(expectedMuted(darkInk), filledPlaceholder.color)

                // Switch back to light while filledField's placeholder is hidden, then clear text:
                // the revealed placeholder must already carry the new light muted color.
                app.frame(0)
                dark.value = false
                flush()
                assertEquals(expectedMuted(lightInk), filledPlaceholder.color)
                value.value = ""
                flush()
                assertFalse(checkNotNull(filledField.placeholderNode).isHidden)
                assertEquals(expectedMuted(lightInk), filledPlaceholder.color)
            }
    }

    @Test
    fun styleColorPrecedenceLiveStyleAndPlaceholderOverrides() {
        val contentColor = signal(blue)
        val dynamicStyleColor = signal(red)
        val staticState = TextState("")
        val liveState = TextState("")
        val overridePlaceholderState = TextState("")
        val unspecifiedContentState = TextState("")
        val translucentContentState = TextState("")
        val disabledInk = 0x611D1B20

        headless {
            Column {
                LocalContentColor(contentColor) {
                    TextField(
                        staticState,
                        style = TextStyle(fontSizeSp = 16f, color = red),
                        placeholder = { Text("Static") },
                    )
                    TextField(
                        liveState,
                        style = TextStyle(fontSizeSp = 16f, color = dynamicStyleColor.value),
                        placeholder = { Text("Live") },
                    )
                    TextField(
                        overridePlaceholderState,
                        placeholder = { Text("Custom", color = green) },
                    )
                }
                LocalContentColor(signal(Unspecified)) {
                    TextField(
                        unspecifiedContentState,
                        placeholder = { Text("Fallback") },
                    )
                }
                LocalContentColor(signal(disabledInk)) {
                    TextField(
                        translucentContentState,
                        placeholder = { Text("Disabled") },
                    )
                }
            }
        }
            .use { app ->
                app.settle()
                val fields = collectFields(app.root)
                assertEquals(5, fields.size)
                val staticField = fields[0]
                val liveField = fields[1]
                val overrideField = fields[2]
                val unspecifiedField = fields[3]
                val translucentField = fields[4]

                val staticPlaceholder = firstTextIn(checkNotNull(staticField.placeholderNode))
                val livePlaceholder = firstTextIn(checkNotNull(liveField.placeholderNode))
                val overridePlaceholder = firstTextIn(checkNotNull(overrideField.placeholderNode))
                val unspecifiedPlaceholder =
                    firstTextIn(checkNotNull(unspecifiedField.placeholderNode))
                val translucentPlaceholder =
                    firstTextIn(checkNotNull(translucentField.placeholderNode))

                // 1. Static explicit style.color overrides LocalContentColor for both text and
                // placeholder.
                assertEquals(red, staticField.textNode.color)
                assertEquals(expectedMuted(red), staticPlaceholder.color)

                // 2. Live style.color updates both text and placeholder in draw phase without
                // layout/remount.
                assertEquals(red, liveField.textNode.color)
                assertEquals(expectedMuted(red), livePlaceholder.color)
                assertFalse(app.host.isLayoutRequested)

                dynamicStyleColor.value = green
                flush()
                assertFalse(
                    app.host.isLayoutRequested,
                    "Color-only live style update must stay draw-phase",
                )
                assertEquals(green, liveField.textNode.color)
                assertEquals(expectedMuted(green), livePlaceholder.color)

                // Switching live style.color to Unspecified falls back to LocalContentColor.
                app.frame(0)
                dynamicStyleColor.value = Unspecified
                flush()
                assertFalse(app.host.isLayoutRequested)
                assertEquals(blue, liveField.textNode.color)
                assertEquals(expectedMuted(blue), livePlaceholder.color)

                // 3. Explicit color on placeholder Text overrides the muted LocalContentColor.
                assertEquals(green, overridePlaceholder.color)
                contentColor.value = darkInk
                flush()
                assertEquals(green, overridePlaceholder.color)
                assertEquals(darkInk, liveField.textNode.color)
                assertEquals(expectedMuted(darkInk), livePlaceholder.color)

                // 4. LocalContentColor holding Unspecified falls back to black / muted black.
                assertEquals(0xFF000000.toInt(), unspecifiedField.textNode.color)
                assertEquals(expectedMuted(0xFF000000.toInt()), unspecifiedPlaceholder.color)

                // 5. Translucent LocalContentColor scales alpha proportionally (stays dimmer than
                // 0x61).
                val disabledAlpha = translucentPlaceholder.color ushr 24
                assertTrue(
                    disabledAlpha in 1 until 0x61,
                    "Expected dimmer alpha than 0x61, got 0x${disabledAlpha.toString(16)}",
                )
                assertEquals(expectedMuted(disabledInk), translucentPlaceholder.color)
            }
    }

    @Test
    fun passwordFieldDisablesCopyAndCutInMenuAndShortcutsWhileKeepingPaste() {
        val companionPwState = TextState("secret1")
        val instancePwState = TextState("secret2")
        val keyboardPwState = TextState("secret3")
        val plainState = TextState("hello")
        val groupedPhoneState = TextState("4155550199")

        headless {
            Column {
                TextField(companionPwState, outputTransformation = PasswordTransformation)
                TextField(instancePwState, outputTransformation = PasswordTransformation('*'))
                TextField(
                    keyboardPwState,
                    keyboardOptions = KeyboardOptions(type = KeyboardType.Password),
                )
                TextField(plainState)
                TextField(
                    groupedPhoneState,
                    keyboardOptions = KeyboardOptions(type = KeyboardType.Phone),
                    outputTransformation = GroupingTransformation(3, 3, 4),
                )
            }
        }
            .use { app ->
                app.settle()
                val fields = collectFields(app.root)
                assertEquals(5, fields.size)
                val clipboard =
                    ApplicationProvider.getApplicationContext<Context>()
                        .getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager

                fun currentClip(): String? =
                    clipboard.primaryClip
                        ?.takeIf { it.itemCount > 0 }
                        ?.getItemAt(0)
                        ?.text
                        ?.toString()

                // Verify all three password field configurations disable copy and cut, while
                // keeping paste.
                for (i in 0..2) {
                    val field = fields[i]
                    val state = checkNotNull(field.state)
                    val original = state.text
                    assertTrue(field.isPassword, "Field #$i should be detected as password")

                    clipboard.setPrimaryClip(ClipData.newPlainText(null, "keep-me"))
                    app.host.focus.requestFocus(field)
                    app.key(KeyEvent.KEYCODE_A, KeyEvent.META_CTRL_ON)
                    assertEquals(0, state.selection.min)
                    assertEquals(original.length, state.selection.max)

                    // Ctrl+C must not leak password to clipboard.
                    app.key(KeyEvent.KEYCODE_C, KeyEvent.META_CTRL_ON)
                    assertEquals("keep-me", currentClip())
                    assertEquals(original, state.text)

                    // Ctrl+X must not leak password to clipboard or delete text.
                    app.key(KeyEvent.KEYCODE_X, KeyEvent.META_CTRL_ON)
                    assertEquals("keep-me", currentClip())
                    assertEquals(original, state.text)

                    // IME context-menu actions must also reject copy and cut.
                    val ic = checkNotNull(app.host.onCreateInputConnection(EditorInfo()))
                    assertFalse(ic.performContextMenuAction(android.R.id.copy))
                    assertFalse(ic.performContextMenuAction(android.R.id.cut))
                    assertEquals("keep-me", currentClip())
                    assertEquals(original, state.text)
                    ic.closeConnection()

                    // Floating clipboard menu omits Cut and Copy, keeps Paste and Select all.
                    val menu = PopupMenu(app.host.context, app.host).menu
                    app.host.populateTextMenu(field, menu)
                    assertNull(menu.findItem(android.R.id.cut), "Password menu must omit Cut")
                    assertNull(menu.findItem(android.R.id.copy), "Password menu must omit Copy")
                    assertNotNull(
                        menu.findItem(android.R.id.paste),
                        "Password menu must keep Paste",
                    )
                    assertNotNull(
                        menu.findItem(android.R.id.selectAll),
                        "Password menu must keep Select all",
                    )

                    // Paste (Ctrl+V) still works on password fields.
                    app.key(KeyEvent.KEYCODE_V, KeyEvent.META_CTRL_ON)
                    assertEquals("keep-me", state.text)
                }

                // Contrast with plain and grouped non-password fields: Cut, Copy, Paste, Select all
                // all work.
                for (i in 3..4) {
                    val field = fields[i]
                    val state = checkNotNull(field.state)
                    val original = state.text
                    assertFalse(field.isPassword, "Field #$i should not be treated as password")

                    val menu = PopupMenu(app.host.context, app.host).menu
                    app.host.populateTextMenu(field, menu)
                    assertNotNull(menu.findItem(android.R.id.cut))
                    assertNotNull(menu.findItem(android.R.id.copy))
                    assertNotNull(menu.findItem(android.R.id.paste))
                    assertNotNull(menu.findItem(android.R.id.selectAll))

                    clipboard.setPrimaryClip(ClipData.newPlainText(null, "stale"))
                    app.host.focus.requestFocus(field)
                    app.key(KeyEvent.KEYCODE_A, KeyEvent.META_CTRL_ON)
                    app.key(KeyEvent.KEYCODE_C, KeyEvent.META_CTRL_ON)
                    assertEquals(original, currentClip())

                    app.key(KeyEvent.KEYCODE_X, KeyEvent.META_CTRL_ON)
                    assertEquals(original, currentClip())
                    assertEquals("", state.text)

                    app.key(KeyEvent.KEYCODE_V, KeyEvent.META_CTRL_ON)
                    assertEquals(original, state.text)
                }
            }
    }

    @Test
    fun disablingTextFieldClearsFocusedFocusVisibleAndPressed() {
        val state = TextState("hello")
        val enabled = signal(true)
        val interaction = crow.style.Interaction()
        headless {
            TextField(state = state, interaction = interaction, enabled = enabled.value)
        }
            .use { app ->
                app.settle()
                val field = collectFields(app.root).single()
                app.key(KeyEvent.KEYCODE_TAB)
                interaction.set(crow.style.Interaction.PRESSED, true)
                app.frame(dtMillis = 0L)
                assertTrue(interaction.has(crow.style.Interaction.FOCUSED))
                assertTrue(interaction.has(crow.style.Interaction.FOCUS_VISIBLE))
                assertTrue(interaction.has(crow.style.Interaction.PRESSED))

                enabled.value = false
                app.frame(dtMillis = 0L)
                assertTrue(interaction.has(crow.style.Interaction.DISABLED), "DISABLED must be set")
                assertFalse(
                    interaction.has(crow.style.Interaction.FOCUSED),
                    "FOCUSED must be cleared on disable",
                )
                assertFalse(
                    interaction.has(crow.style.Interaction.FOCUS_VISIBLE),
                    "FOCUS_VISIBLE must be cleared on disable",
                )
                assertFalse(
                    interaction.has(crow.style.Interaction.PRESSED),
                    "PRESSED must be cleared on disable",
                )
            }
    }

    @Test
    fun aSingleLineThatFitsIsPlacedByItsAlignmentAndDirection() {
        fun caretFor(align: TextAlign, text: String, rtl: Boolean = false): Int {
            var x = -1
            val direction = if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr
            headless(widthDp = 200, heightDp = 80, density = 1f, layoutDirection = direction) {
                    TextField(TextState(text), style = TextStyle(fontSizeSp = 16f, textAlign = align))
                }
                .use { app ->
                    app.settle()
                    val bounds = IntArray(3)
                    collectFields(app.root).single().caretBounds(bounds)
                    x = bounds[0]
                }
            return x
        }
        // The caret of an empty field shows where its text would begin.
        assertEquals(0, caretFor(TextAlign.Start, ""))
        assertEquals(98, caretFor(TextAlign.Center, ""))
        assertEquals(196, caretFor(TextAlign.End, ""))
        assertEquals(196, caretFor(TextAlign.Start, "", rtl = true), "start is the right edge in RTL")

        // At the end of a centered word, half the word is right of the middle.
        val word = caretFor(TextAlign.Start, "Raven")
        assertEquals(98f + word / 2f, caretFor(TextAlign.Center, "Raven").toFloat(), 2f)
        // A long line still scrolls to its caret.
        assertTrue(caretFor(TextAlign.Center, "Raven ".repeat(40)) in 190..200)
    }
}
