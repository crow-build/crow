package crow.lens

import android.view.KeyEvent
import crow.runtime.LayoutDirection
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.style.Interaction
import crow.symbols.Symbols
import crow.symbols.rounded.Add
import crow.symbols.rounded.Delete
import crow.symbols.rounded.Home
import crow.symbols.rounded.Search
import crow.symbols.rounded.Settings
import crow.symbols.rounded.Share
import crow.symbols.rounded.Star
import crow.ui.AnchorRef
import crow.ui.Column
import crow.ui.Icon
import crow.ui.Modifier
import crow.ui.SelectionGroupState
import crow.ui.Text
import crow.ui.WithLayoutDirection
import crow.ui.anchor
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.onFocusChanged
import crow.ui.padding
import crow.ui.test.headless
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Headless smoke tests verifying roving focus and typeahead adoption across all Lens composite
 * widgets (`Tabs`, `SegmentedControl`, `TabBar`, `Toolbar`, `RadioGroup`, `Menu`).
 */
@RunWith(RobolectricTestRunner::class)
class LensRovingFocusTest {

    @Test
    fun lensTabsSingleTabStopSelectionFollowsFocusRtlAndTypeahead() {
        val state = SelectionGroupState.single("overview", allowEmpty = false)
        val changes = ArrayList<String>()
        var focusedLabel: String? = null

        headless(widthDp = 360, heightDp = 300) {
                LensTheme {
                    Column(Modifier.fillMaxSize().padding(12.dp)) {
                        Button(
                            onClick = {},
                            modifier = Modifier.onFocusChanged { if (it) focusedLabel = "Before" },
                        ) {
                            Text("Before")
                        }
                        Tabs(state = state, onValueChange = { changes += it }) {
                            TabList {
                                TabTrigger(
                                    value = "overview",
                                    label = "Overview",
                                    modifier =
                                        Modifier.onFocusChanged {
                                            if (it) focusedLabel = "Overview"
                                        },
                                )
                                TabTrigger(
                                    value = "billing",
                                    label = "Billing",
                                    enabled = false,
                                    modifier =
                                        Modifier.onFocusChanged {
                                            if (it) focusedLabel = "Billing"
                                        },
                                )
                                TabTrigger(
                                    value = "settings",
                                    label = "Settings",
                                    modifier =
                                        Modifier.onFocusChanged {
                                            if (it) focusedLabel = "Settings"
                                        },
                                )
                            }
                            TabContent("overview") { Text("Overview panel") }
                            TabContent("settings") { Text("Settings panel") }
                        }
                        Button(
                            onClick = {},
                            modifier = Modifier.onFocusChanged { if (it) focusedLabel = "After" },
                        ) {
                            Text("After")
                        }
                    }
                }
            }
            .use { app ->
                app.key(KeyEvent.KEYCODE_TAB) // Before
                assertEquals("Before", focusedLabel)
                app.key(KeyEvent.KEYCODE_TAB) // Enters TabList on selected "Overview"
                assertEquals("Overview", focusedLabel)
                assertTrue(changes.isEmpty(), "Tab entry must not fire onValueChange")

                // ArrowRight skips disabled "Billing" and automatically selects "Settings"
                app.key(KeyEvent.KEYCODE_DPAD_RIGHT)
                assertEquals("Settings", focusedLabel)
                assertEquals("settings", state.selectedItem.value)
                assertEquals(listOf("settings"), changes)

                // ArrowRight wraps to "Overview" and selects it
                app.key(KeyEvent.KEYCODE_DPAD_RIGHT)
                assertEquals("Overview", focusedLabel)
                assertEquals("overview", state.selectedItem.value)

                // Typeahead 'S' jumps to and selects "Settings"
                app.key(KeyEvent.KEYCODE_S)
                assertEquals("Settings", focusedLabel)
                assertEquals("settings", state.selectedItem.value)

                // Single Tab stop exits directly to After
                app.key(KeyEvent.KEYCODE_TAB)
                assertEquals("After", focusedLabel)
            }

        // RTL flips horizontal arrows
        val rtlState = SelectionGroupState.single("a", allowEmpty = false)
        headless(widthDp = 360, heightDp = 200) {
                LensTheme {
                    WithLayoutDirection(LayoutDirection.Rtl) {
                        Tabs(state = rtlState) {
                            TabList {
                                TabTrigger("a", "One")
                                TabTrigger("b", "Two")
                            }
                        }
                    }
                }
            }
            .use { app ->
                app.key(KeyEvent.KEYCODE_TAB)
                assertEquals("a", rtlState.selectedItem.value)
                app.key(KeyEvent.KEYCODE_DPAD_LEFT)
                assertEquals("b", rtlState.selectedItem.value)
            }
    }

    @Test
    fun lensSegmentedControlSingleTabStopSelectionFollowsFocusAndTypeahead() {
        var selected by signal(1)
        var focusedLabel: String? = null

        headless(widthDp = 360, heightDp = 240) {
                LensTheme {
                    Column(Modifier.fillMaxSize().padding(12.dp)) {
                        Button(
                            onClick = {},
                            modifier = Modifier.onFocusChanged { if (it) focusedLabel = "Before" },
                        ) {
                            Text("Before")
                        }
                        SegmentedControl(
                            items = listOf("Day", "Week", "Month"),
                            selected = selected,
                            onSelect = { selected = it },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Button(
                            onClick = {},
                            modifier = Modifier.onFocusChanged { if (it) focusedLabel = "After" },
                        ) {
                            Text("After")
                        }
                    }
                }
            }
            .use { app ->
                app.key(KeyEvent.KEYCODE_TAB) // Before
                app.key(KeyEvent.KEYCODE_TAB) // Enters on selected index 1 ("Week")
                assertEquals(1, selected)

                app.key(KeyEvent.KEYCODE_DPAD_RIGHT) // -> 2 ("Month")
                assertEquals(2, selected)

                app.key(KeyEvent.KEYCODE_DPAD_RIGHT) // wraps -> 0 ("Day")
                assertEquals(0, selected)

                app.key(KeyEvent.KEYCODE_M) // typeahead -> 2 ("Month")
                assertEquals(2, selected)

                app.key(KeyEvent.KEYCODE_TAB) // exits in one step to After
                assertEquals("After", focusedLabel)
            }
    }

    @Test
    fun lensTabBarMovesFocusWithoutSelectingAndKeepsActionButtonSeparate() {
        var selected by signal(0)
        var actionClicks = 0
        var focusedLabel: String? = null

        headless(widthDp = 360, heightDp = 240) {
                LensTheme {
                    Column(Modifier.fillMaxSize()) {
                        Button(
                            onClick = {},
                            modifier = Modifier.onFocusChanged { if (it) focusedLabel = "Before" },
                        ) {
                            Text("Before")
                        }
                        TabBar(
                            items =
                                listOf(
                                    TabItem("Home", Symbols.Rounded.Home),
                                    TabItem("Search", Symbols.Rounded.Search),
                                    TabItem("Settings", Symbols.Rounded.Settings),
                                ),
                            selected = selected,
                            onSelect = { selected = it },
                            navigationBarInsets = false,
                            action = {
                                ToolbarButton(
                                    onClick = { actionClicks++ },
                                    modifier =
                                        Modifier.onFocusChanged {
                                            if (it) focusedLabel = "ActionOrb"
                                        },
                                ) {
                                    Icon(Symbols.Rounded.Add, size = 20.dp)
                                }
                            },
                        )
                    }
                }
            }
            .use { app ->
                app.key(KeyEvent.KEYCODE_TAB) // Before
                assertEquals("Before", focusedLabel)

                app.key(KeyEvent.KEYCODE_TAB) // Enters TabBar on selected Home (0)
                app.key(KeyEvent.KEYCODE_DPAD_RIGHT) // Focuses Search (1), does NOT switch route
                assertEquals(0, selected, "TabBar arrows must not switch route before activation")

                app.key(KeyEvent.KEYCODE_ENTER) // Activates Search (1)
                assertEquals(1, selected)

                // Tab leaves TabBar capsule in one step and lands on trailing action orb
                app.key(KeyEvent.KEYCODE_TAB)
                assertEquals("ActionOrb", focusedLabel)
                app.key(KeyEvent.KEYCODE_ENTER)
                assertEquals(1, actionClicks)
            }
    }

    @Test
    fun lensToolbarRemembersLastButtonSkipsDisabledAndDisablesTypeahead() {
        var clicks = ArrayList<String>()
        var focusedLabel: String? = null

        headless(widthDp = 360, heightDp = 240) {
                LensTheme {
                    Column(Modifier.fillMaxSize().padding(12.dp)) {
                        Button(
                            onClick = {},
                            modifier = Modifier.onFocusChanged { if (it) focusedLabel = "Before" },
                        ) {
                            Text("Before")
                        }
                        Toolbar {
                            ToolbarButton(
                                onClick = { clicks += "share" },
                                modifier =
                                    Modifier.onFocusChanged { if (it) focusedLabel = "Share" },
                            ) {
                                Icon(Symbols.Rounded.Share, size = 20.dp)
                            }
                            ToolbarButton(
                                onClick = { clicks += "delete" },
                                enabled = false,
                                modifier =
                                    Modifier.onFocusChanged { if (it) focusedLabel = "Delete" },
                            ) {
                                Icon(Symbols.Rounded.Delete, size = 20.dp)
                            }
                            ToolbarButton(
                                onClick = { clicks += "star" },
                                modifier =
                                    Modifier.onFocusChanged { if (it) focusedLabel = "Star" },
                            ) {
                                Icon(Symbols.Rounded.Star, size = 20.dp)
                            }
                        }
                        Button(
                            onClick = {},
                            modifier = Modifier.onFocusChanged { if (it) focusedLabel = "After" },
                        ) {
                            Text("After")
                        }
                    }
                }
            }
            .use { app ->
                app.key(KeyEvent.KEYCODE_TAB) // Before
                app.key(KeyEvent.KEYCODE_TAB) // Enters Toolbar on Share
                assertEquals("Share", focusedLabel)

                // ArrowRight skips disabled Delete -> Star; does NOT click
                app.key(KeyEvent.KEYCODE_DPAD_RIGHT)
                assertEquals("Star", focusedLabel)
                assertTrue(clicks.isEmpty())

                // Enter clicks Star
                app.key(KeyEvent.KEYCODE_ENTER)
                assertEquals(listOf("star"), clicks)

                // Tab exits in one step to After; returning from Before via forward Tab must
                // remember Star (not reset to Share!)
                app.key(KeyEvent.KEYCODE_TAB)
                assertEquals("After", focusedLabel)
                app.key(KeyEvent.KEYCODE_TAB, KeyEvent.META_SHIFT_ON)
                assertEquals("Star", focusedLabel)
                app.key(KeyEvent.KEYCODE_TAB, KeyEvent.META_SHIFT_ON)
                assertEquals("Before", focusedLabel)
                app.key(KeyEvent.KEYCODE_TAB)
                assertEquals(
                    "Star",
                    focusedLabel,
                    "Forward Tab into Toolbar must remember last focused button (Star)",
                )
            }
    }

    @Test
    fun lensRadioGroupInheritsCoreRovingFocusAndTypeahead() {
        var choice by signal("a")
        var focusedLabel: String? = null

        headless(widthDp = 360, heightDp = 240) {
                LensTheme {
                    Column(Modifier.fillMaxSize().padding(12.dp)) {
                        RadioGroup {
                            RadioItem(
                                selected = choice == "a",
                                onClick = { choice = "a" },
                                label = "Apple",
                                modifier =
                                    Modifier.onFocusChanged { if (it) focusedLabel = "Apple" },
                            )
                            RadioItem(
                                selected = choice == "b",
                                onClick = { choice = "b" },
                                label = "Banana",
                                enabled = false,
                                modifier =
                                    Modifier.onFocusChanged { if (it) focusedLabel = "Banana" },
                            )
                            RadioItem(
                                selected = choice == "c",
                                onClick = { choice = "c" },
                                label = "Cherry",
                                modifier =
                                    Modifier.onFocusChanged { if (it) focusedLabel = "Cherry" },
                            )
                        }
                        Button(
                            onClick = {},
                            modifier = Modifier.onFocusChanged { if (it) focusedLabel = "After" },
                        ) {
                            Text("After")
                        }
                    }
                }
            }
            .use { app ->
                app.key(KeyEvent.KEYCODE_TAB)
                assertEquals("Apple", focusedLabel)

                app.key(KeyEvent.KEYCODE_DPAD_DOWN)
                assertEquals("c", choice)
                assertEquals("Cherry", focusedLabel)

                app.key(KeyEvent.KEYCODE_A)
                assertEquals("a", choice)
                assertEquals("Apple", focusedLabel)

                app.key(KeyEvent.KEYCODE_TAB)
                assertEquals("After", focusedLabel)
            }
    }

    @Test
    fun lensMenuTouchOpenStaysUnfocusedAndKeyboardOpenFocusesFirstWithTypeaheadAndEscapeRestore() {
        var open by signal(false)
        val anchorRef = AnchorRef()
        val triggerInteraction = Interaction()
        val renameInteraction = Interaction()
        val deleteInteraction = Interaction()
        val clicked = ArrayList<String>()

        headless(widthDp = 360, heightDp = 400) {
                LensTheme {
                    Column(Modifier.fillMaxSize().padding(16.dp)) {
                        Button(
                            onClick = { open = true },
                            interaction = triggerInteraction,
                            modifier = Modifier.anchor(anchorRef),
                        ) {
                            Text("Actions")
                        }
                        Menu(open = open, anchor = anchorRef, onDismissRequest = { open = false }) {
                            MenuItem(
                                label = "Disabled",
                                onClick = { clicked += "disabled" },
                                enabled = false,
                            )
                            MenuItem(
                                label = "Rename",
                                onClick = {
                                    clicked += "rename"
                                    open = false
                                },
                                interaction = renameInteraction,
                            )
                            MenuDivider()
                            MenuItem(
                                label = "تنظیمات",
                                onClick = {
                                    clicked += "settings"
                                    open = false
                                },
                            )
                            MenuItem(
                                label = "Delete",
                                onClick = {
                                    clicked += "delete"
                                    open = false
                                },
                                destructive = true,
                                interaction = deleteInteraction,
                            )
                        }
                    }
                }
            }
            .use { app ->
                // 1. Touch open leaves menu unfocused (no focus ring)
                app.tap("Actions")
                assertTrue(open)
                assertNull(app.host.focus.focused)
                assertFalse(renameInteraction.has(Interaction.FOCUS_VISIBLE))

                // Dismiss via Escape
                app.key(KeyEvent.KEYCODE_ESCAPE)
                assertFalse(open)

                // 2. Keyboard open (Tab -> Enter) focuses first enabled item ("Rename") with
                // focus ring
                app.key(KeyEvent.KEYCODE_TAB)
                assertTrue(triggerInteraction.has(Interaction.FOCUS_VISIBLE))
                app.key(KeyEvent.KEYCODE_ENTER)
                assertTrue(open)
                assertTrue(
                    renameInteraction.has(Interaction.FOCUS_VISIBLE),
                    "Keyboard-opened Menu must focus first enabled item with focus visible",
                )

                // ArrowDown skips divider; typeahead 'd' jumps to Delete without clicking
                app.key(KeyEvent.KEYCODE_D)
                assertTrue(deleteInteraction.has(Interaction.FOCUS_VISIBLE))
                assertTrue(clicked.isEmpty(), "Typeahead in Menu must not invoke item click")

                // ArrowDown wraps from Delete back to Rename (skipping disabled) and resets
                // typeahead before Unicode Persian typeahead
                app.key(KeyEvent.KEYCODE_DPAD_DOWN)
                assertTrue(renameInteraction.has(Interaction.FOCUS_VISIBLE))

                // Unicode Persian typeahead works inside Menu
                app.keyChar("تنظيم")
                app.key(KeyEvent.KEYCODE_ENTER)
                assertEquals(listOf("settings"), clicked)
                assertFalse(open)

                // Re-open with Space and Escape: focus returns to trigger with focus visible
                assertTrue(triggerInteraction.has(Interaction.FOCUS_VISIBLE))
                app.key(KeyEvent.KEYCODE_SPACE)
                assertTrue(open)
                assertTrue(renameInteraction.has(Interaction.FOCUS_VISIBLE))
                app.key(KeyEvent.KEYCODE_ESCAPE)
                assertFalse(open)
                assertTrue(
                    triggerInteraction.has(Interaction.FOCUS_VISIBLE),
                    "Closing keyboard-opened Menu via Escape must restore trigger focus ring",
                )
            }
    }

    @Test
    fun lensMenuTriggerArrowDownOpensFirstAndArrowUpOpensLast() {
        var open by signal(false)
        val anchorRef = AnchorRef()
        val firstInteraction = Interaction()
        val lastInteraction = Interaction()
        headless(widthDp = 360, heightDp = 300) {
                LensTheme {
                    Column(Modifier.fillMaxSize().padding(16.dp)) {
                        Button(onClick = { open = true }, modifier = Modifier.anchor(anchorRef)) {
                            Text("Actions")
                        }
                        Menu(open = open, anchor = anchorRef, onDismissRequest = { open = false }) {
                            MenuItem(
                                label = "First",
                                onClick = {},
                                interaction = firstInteraction,
                            )
                            MenuItem(
                                label = "Last",
                                onClick = {},
                                interaction = lastInteraction,
                            )
                        }
                    }
                }
            }
            .use { app ->
                app.key(KeyEvent.KEYCODE_TAB)
                app.key(KeyEvent.KEYCODE_DPAD_UP)
                app.settle()
                assertTrue(open)
                assertTrue(lastInteraction.has(Interaction.FOCUS_VISIBLE))
                open = false
                app.settle()
                app.key(KeyEvent.KEYCODE_DPAD_DOWN)
                app.settle()
                assertTrue(open, "focus came back to the button")
                assertTrue(firstInteraction.has(Interaction.FOCUS_VISIBLE))
            }
    }
}
