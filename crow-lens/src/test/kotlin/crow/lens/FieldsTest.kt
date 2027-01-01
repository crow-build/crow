package crow.lens

import crow.runtime.TextState
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.style.Interaction
import crow.ui.Box
import crow.ui.Column
import crow.ui.CrowSemanticsSpi
import crow.ui.GlassGroup
import crow.ui.ImeAction
import crow.ui.KeyboardOptions
import crow.ui.KeyboardType
import crow.ui.Modifier
import crow.ui.SemanticNode
import crow.ui.Text
import crow.ui.dp
import crow.ui.fillMaxWidth
import crow.ui.node.LNode
import crow.ui.node.TextFieldNode
import crow.ui.padding
import crow.ui.test.HeadlessApp
import crow.ui.test.headless
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Headless host tests for Lens form fields: Input, TextArea, ListTextField, ListTextArea,
 * SearchField, OtpInput.
 */
@RunWith(RobolectricTestRunner::class)
class FieldsTest {
    @Test
    fun inputTypingFocusRingErrorAndImeAction() {
        val value = signal("")
        var error by signal<String?>(null)
        val interaction = Interaction()
        val imeActions = ArrayList<ImeAction>()

        headless {
            LensTheme {
                Column(Modifier.fillMaxWidth().padding(16.dp)) {
                    Input(
                        value = value,
                        placeholder = "Email",
                        error = error,
                        leading = { Text("@") },
                        trailing = { Text(".com") },
                        keyboardOptions =
                            KeyboardOptions(type = KeyboardType.Email, imeAction = ImeAction.Next),
                        onImeAction = { action ->
                            imeActions += action
                            true
                        },
                        interaction = interaction,
                    )
                    Box(Modifier.padding(top = 24.dp)) {
                        Text("Outside")
                    }
                }
            }
        }
            .use { app ->
                app.settle()
                assertFalse(interaction.has(Interaction.FOCUSED))
                assertFalse(interaction.has(Interaction.ERROR))
                assertNotNull(app.findOrNull("@"))
                assertNotNull(app.findOrNull(".com"))

                // Tap the field: focuses it and activates the focus ring.
                app.tapField(0)
                app.settle()
                assertTrue(interaction.has(Interaction.FOCUSED))

                app.type("ada")
                app.settle()
                assertEquals("ada", value.value)

                // IME action passes through.
                app.imeAction()
                app.settle()
                assertEquals(listOf(ImeAction.Next), imeActions)

                // Live error message and error interaction flag.
                error = "Enter a valid email"
                app.settle()
                assertTrue(interaction.has(Interaction.ERROR))
                assertNotNull(app.findOrNull("Enter a valid email"))

                error = null
                app.settle()
                assertFalse(interaction.has(Interaction.ERROR))
                assertNull(app.findOrNull("Enter a valid email"))
            }
    }

    @Test
    fun disabledInputDoesNotFocusOrAcceptTypingUntilEnabled() {
        val state = TextState("Locked")
        var enabled by signal(false)
        val interaction = Interaction()

        headless {
            LensTheme {
                Column(Modifier.fillMaxWidth().padding(16.dp)) {
                    Input(state = state, enabled = enabled, interaction = interaction)
                }
            }
        }
            .use { app ->
                app.settle()
                assertTrue(interaction.has(Interaction.DISABLED))
                app.tap("Locked")
                app.settle()
                assertFalse(interaction.has(Interaction.FOCUSED))
                assertFalse(app.host.onCheckIsTextEditor())

                enabled = true
                app.settle()
                assertFalse(interaction.has(Interaction.DISABLED))
                app.tap("Locked")
                app.settle()
                assertTrue(interaction.has(Interaction.FOCUSED))
                app.type("!")
                app.settle()
                assertEquals("Locked!", state.text)
            }
    }

    @OptIn(CrowSemanticsSpi::class)
    @Test
    fun listTextAreaFillsItsRowGrowsAndNamesItself() {
        val state = TextState("")

        headless(density = 1f) {
                LensTheme {
                    ListGroup(header = "Notes") {
                        ListTextArea(
                            label = "What to remember",
                            state = state,
                            minLines = 2,
                            maxLines = 4,
                        )
                    }
                }
            }
            .use { app ->
                app.settle()
                val scroll = checkNotNull(findFirstScroll(app.root))
                assertEquals(48, scroll.measuredHeight, "two lines of body text")
                fun labels(node: SemanticNode): List<String> =
                    listOfNotNull(node.fieldLabel) + node.children.flatMap(::labels)
                assertEquals(listOf("What to remember"), labels(app.semanticWindow.root()))
                app.tapField(0)
                app.type("1\n2\n3")
                app.settle()
                assertEquals("1\n2\n3", state.text)
                assertEquals(72, scroll.measuredHeight, "grows with its text")
                state.setText("1\n2\n3\n4\n5\n6")
                app.settle()
                assertEquals(96, scroll.measuredHeight, "and stops at maxLines")
            }
    }

    @Test
    fun textAreaGrowsUpToMaxLinesThenCapsAndScrolls() {
        val state = TextState("Line 1")

        headless {
            LensTheme {
                Column(Modifier.fillMaxWidth().padding(16.dp)) {
                    TextArea(
                        state = state,
                        minLines = 2,
                        maxLines = 4,
                        placeholder = "Notes",
                    )
                }
            }
        }
            .use { app ->
                app.settle()
                val scrollNode = findFirstScroll(app.root)
                assertNotNull(scrollNode, "TextArea should host a VerticalScroll")
                val heightAt1Line = scrollNode.measuredHeight
                assertFalse(scrollNode.canScroll(1), "1 line should not overflow minLines=2")

                // Grow past minLines (2) to 4 lines: viewport height must increase.
                state.setText("Line 1\nLine 2\nLine 3\nLine 4")
                app.settle()
                val heightAt4Lines = scrollNode.measuredHeight
                assertTrue(
                    heightAt4Lines > heightAt1Line,
                    "Expected TextArea to grow from 1 line ($heightAt1Line px) to 4 lines ($heightAt4Lines px)",
                )

                // Grow well past maxLines (4) to 10 and 20 lines: viewport height caps and becomes
                // scrollable.
                state.setText((1..10).joinToString("\n") { "Line $it" })
                app.settle()
                val heightAt10Lines = scrollNode.measuredHeight
                assertTrue(
                    scrollNode.canScroll(1),
                    "Expected TextArea past maxLines to be scrollable",
                )

                state.setText((1..20).joinToString("\n") { "Line $it" })
                app.settle()
                val heightAt20Lines = scrollNode.measuredHeight
                assertEquals(
                    heightAt10Lines,
                    heightAt20Lines,
                    "TextArea height must stay capped at maxLines",
                )
            }
    }

    @Test
    fun listTextFieldEditsInsideListGroup() {
        val first = signal("")
        val last = signal("")

        headless {
            LensTheme {
                ListGroup(header = "Profile") {
                    ListTextField(label = "First", value = first, placeholder = "Ada")
                    ListTextField(
                        label = "Last",
                        value = last,
                        placeholder = "Lovelace",
                        divider = false,
                    )
                }
            }
        }
            .use { app ->
                app.settle()
                assertNotNull(app.findOrNull("First"))
                assertNotNull(app.findOrNull("Last"))

                app.tapField(0)
                app.settle()
                app.type("Grace")
                app.settle()
                assertEquals("Grace", first.value)

                app.tapField(1)
                app.settle()
                app.type("Hopper")
                app.settle()
                assertEquals("Hopper", last.value)
            }
    }

    @Test
    fun searchFieldStandaloneClearsAndDispatchesSearchAction() {
        val query = signal("")
        var searched = 0

        headless {
            LensTheme {
                Column(Modifier.fillMaxWidth().padding(16.dp)) {
                    SearchField(
                        value = query,
                        placeholder = "Search docs",
                        onImeAction = { action ->
                            if (action == ImeAction.Search) searched++
                            true
                        },
                    )
                }
            }
        }
            .use { app ->
                app.settle()
                assertNull(app.findOrNull("Clear search"))

                app.tapField(0)
                app.settle()
                app.type("glass")
                app.settle()
                assertEquals("glass", query.value)
                assertNotNull(app.findOrNull("Clear search"))

                app.imeAction()
                app.settle()
                assertEquals(1, searched)

                app.tap("Clear search")
                app.settle()
                assertEquals("", query.value)
                assertNull(app.findOrNull("Clear search"))
            }
    }

    @Test
    fun searchFieldExpandsFromGlassButtonAndCollapsesOnCancel() {
        val query = signal("")
        val expanded = signal(false)
        var cancelled = 0

        headless {
            LensTheme {
                Column(Modifier.fillMaxWidth().padding(16.dp)) {
                    GlassGroup(Modifier.fillMaxWidth(), style = LensGlass.Chrome, spacing = 12.dp) {
                        SearchField(
                            value = query,
                            placeholder = "Search items",
                            expandFrom = "search-bar",
                            expanded = expanded,
                            onCancel = { cancelled++ },
                        )
                    }
                }
            }
        }
            .use { app ->
                app.settle()
                assertFalse(expanded.value)
                val buttonBounds = app.find("Search items")
                assertEquals(44f, buttonBounds.width, 1f)
                assertEquals(44f, buttonBounds.height, 1f)
                assertNull(app.findOrNull("Cancel"))

                // Tap the collapsed glass search button -> expands into field + Cancel.
                app.tap("Search items")
                app.settle()
                assertTrue(expanded.value)
                assertNotNull(app.findOrNull("Cancel"))

                // It came up focused: typing goes straight in, no tap on the field.
                assertTrue(
                    app.host.focus.focused is crow.ui.node.TextFieldNode,
                    "the expanded field takes focus",
                )
                app.type("lens")
                app.settle()
                assertEquals("lens", query.value)

                // Tap Cancel -> clears query, calls onCancel, collapses back to 44 dp button.
                app.tap("Cancel")
                app.settle()
                assertFalse(expanded.value)
                assertEquals("", query.value)
                assertEquals(1, cancelled)
                assertNull(app.findOrNull("Cancel"))
                val collapsedBounds = app.find("Search items")
                assertEquals(44f, collapsedBounds.width, 1f)
            }
    }

    @Test
    fun otpInputPasteFiltersAndFillsAllSlotsAndBackspaceCrossesSlots() {
        val code = signal("")
        val completed = ArrayList<String>()
        var error by signal<String?>(null)

        headless {
            LensTheme {
                Column(Modifier.fillMaxWidth().padding(16.dp)) {
                    OtpInput(
                        length = 6,
                        value = code,
                        separatorAfter = 3,
                        error = error,
                        onComplete = { completed += it },
                    )
                }
            }
        }
            .use { app ->
                app.settle()
                // Tap the hidden TextField covering the OTP slots.
                app.tapField(0)
                app.settle()

                // Paste a formatted 6-digit code with a dash and trailing extra digits.
                val ic =
                    checkNotNull(
                        app.host.onCreateInputConnection(android.view.inputmethod.EditorInfo())
                    )
                try {
                    ic.commitText("482-91599", 1)
                } finally {
                    ic.closeConnection()
                }
                app.settle()
                assertEquals("482915", code.value)
                assertEquals(listOf("482915"), completed)
                for (ch in "482915") {
                    assertNotNull(app.findOrNull(ch.toString()), "Expected slot showing '$ch'")
                }

                // Backspace walks smoothly back across the separator boundary (slots 5 -> 4 -> 3 ->
                // 2).
                app.type("\b\b\b\b")
                app.settle()
                assertEquals("48", code.value)
                assertNull(app.findOrNull("2"))
                assertNull(app.findOrNull("9"))

                // Typing resumes from slot 2.
                app.type("7654")
                app.settle()
                assertEquals("487654", code.value)
                assertEquals(listOf("482915", "487654"), completed)

                // Error state displays live message.
                error = "Code expired"
                app.settle()
                assertNotNull(app.findOrNull("Code expired"))
            }
    }

    private fun HeadlessApp.tapField(index: Int) {
        val fields = findAll { it is TextFieldNode }
        assertTrue(
            index < fields.size,
            "Expected TextField #$index, found ${fields.size}\n${dump()}",
        )
        val b = fields[index]
        tap(b.centerX, b.centerY)
    }

    private fun findFirstScroll(node: LNode): LNode? {
        if (node.kind == LNode.SCROLL) return node
        for (i in 0 until node.childCount) {
            findFirstScroll(node.child(i))?.let {
                return it
            }
        }
        return null
    }
}
