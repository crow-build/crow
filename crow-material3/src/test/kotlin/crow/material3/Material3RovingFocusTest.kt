package crow.material3

import android.view.KeyEvent
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.style.Interaction
import crow.ui.AnchorRef
import crow.ui.Column
import crow.ui.Modifier
import crow.ui.RadioGroup
import crow.ui.Row
import crow.ui.ScrollState
import crow.ui.Text
import crow.ui.anchor
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.onFocusChanged
import crow.ui.padding
import crow.ui.test.headless
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Ignore
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Headless smoke tests verifying roving focus and typeahead adoption across Material 3 composite
 * components (`PrimaryTabRow`, `ScrollableTabRow`, `SingleChoiceSegmentedButtonRow`,
 * `MultiChoiceSegmentedButtonRow`, `DropdownMenu`, `NavigationBar`, `NavigationRail`, and
 * `RadioButton` inside `RadioGroup`).
 */
@RunWith(RobolectricTestRunner::class)
class Material3RovingFocusTest {

    @Test
    fun primaryAndScrollableTabRowsFollowFocusSkipDisabledAndScrollIntoView() {
        var selected by signal(0)
        var focusedLabel: String? = null

        headless(widthDp = 360, heightDp = 300) {
                MaterialTheme {
                    Column(Modifier.fillMaxSize()) {
                        Button(
                            onClick = {},
                            modifier = Modifier.onFocusChanged { if (it) focusedLabel = "Before" },
                        ) {
                            Text("Before")
                        }
                        PrimaryTabRow(selectedTabIndex = selected) {
                            Tab(
                                selected = selected == 0,
                                onClick = { selected = 0 },
                                text = { Text("Home") },
                                modifier =
                                    Modifier.onFocusChanged { if (it) focusedLabel = "Home" },
                            )
                            Tab(
                                selected = selected == 1,
                                onClick = { selected = 1 },
                                enabled = false,
                                text = { Text("Locked") },
                                modifier =
                                    Modifier.onFocusChanged { if (it) focusedLabel = "Locked" },
                            )
                            Tab(
                                selected = selected == 2,
                                onClick = { selected = 2 },
                                text = { Text("Profile") },
                                modifier =
                                    Modifier.onFocusChanged { if (it) focusedLabel = "Profile" },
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
                app.key(KeyEvent.KEYCODE_TAB) // Before
                app.key(KeyEvent.KEYCODE_TAB) // Enters on selected Home (0)
                assertEquals("Home", focusedLabel)

                // ArrowRight skips disabled Locked -> selects Profile (2)
                app.key(KeyEvent.KEYCODE_DPAD_RIGHT)
                assertEquals("Profile", focusedLabel)
                assertEquals(2, selected)

                // ArrowRight wraps -> selects Home (0)
                app.key(KeyEvent.KEYCODE_DPAD_RIGHT)
                assertEquals("Home", focusedLabel)
                assertEquals(0, selected)

                // Typeahead 'P' jumps to and selects Profile (2)
                app.key(KeyEvent.KEYCODE_P)
                assertEquals("Profile", focusedLabel)
                assertEquals(2, selected)

                // Single Tab stop exits straight to After
                app.key(KeyEvent.KEYCODE_TAB)
                assertEquals("After", focusedLabel)
            }

        // ScrollableTabRow scrolls to reveal distant tab on End
        var scrollSelected by signal(0)
        val scrollState = ScrollState()
        headless(widthDp = 240, heightDp = 160) {
                MaterialTheme {
                    ScrollableTabRow(
                        selectedTabIndex = scrollSelected,
                        scrollState = scrollState,
                    ) {
                        for (i in 0 until 8) {
                            Tab(
                                selected = scrollSelected == i,
                                onClick = { scrollSelected = i },
                                text = { Text("Tab $i") },
                            )
                        }
                    }
                }
            }
            .use { app ->
                app.key(KeyEvent.KEYCODE_TAB)
                assertEquals(0, scrollSelected)
                app.key(KeyEvent.KEYCODE_MOVE_END)
                assertEquals(7, scrollSelected)
                assertTrue(scrollState.value > 0, "ScrollableTabRow must scroll to reveal End tab")
            }
    }

    @Test
    fun singleAndMultiChoiceSegmentedButtonRowsFollowRespectiveSelectionRules() {
        var singleSelected by signal(0)
        var multiA by signal(false)
        var multiB by signal(false)
        var focusedLabel: String? = null

        headless(widthDp = 360, heightDp = 320) {
                MaterialTheme {
                    Column(Modifier.fillMaxSize().padding(12.dp)) {
                        SingleChoiceSegmentedButtonRow {
                            val labels = listOf("List", "Grid", "Map")
                            for ((i, label) in labels.withIndex()) {
                                SegmentedButton(
                                    selected = singleSelected == i,
                                    onClick = { singleSelected = i },
                                    shape = SegmentedButtonDefaults.itemShape(i, labels.size),
                                    modifier =
                                        Modifier.onFocusChanged { if (it) focusedLabel = label },
                                ) {
                                    Text(label)
                                }
                            }
                        }
                        MultiChoiceSegmentedButtonRow {
                            SegmentedButton(
                                checked = multiA,
                                onCheckedChange = { multiA = it },
                                shape = SegmentedButtonDefaults.itemShape(0, 2),
                                modifier =
                                    Modifier.onFocusChanged { if (it) focusedLabel = "Bold" },
                            ) {
                                Text("Bold")
                            }
                            SegmentedButton(
                                checked = multiB,
                                onCheckedChange = { multiB = it },
                                shape = SegmentedButtonDefaults.itemShape(1, 2),
                                modifier =
                                    Modifier.onFocusChanged { if (it) focusedLabel = "Italic" },
                            ) {
                                Text("Italic")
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
                // SingleChoice: selection follows focus
                app.key(KeyEvent.KEYCODE_TAB)
                assertEquals("List", focusedLabel)
                assertEquals(0, singleSelected)

                app.key(KeyEvent.KEYCODE_DPAD_RIGHT)
                assertEquals("Grid", focusedLabel)
                assertEquals(1, singleSelected)

                app.key(KeyEvent.KEYCODE_M) // typeahead -> Map
                assertEquals("Map", focusedLabel)
                assertEquals(2, singleSelected)

                // Tab moves in one step to MultiChoiceSegmentedButtonRow
                app.key(KeyEvent.KEYCODE_TAB)
                assertEquals("Bold", focusedLabel)
                assertFalse(multiA)

                // MultiChoice: arrows move focus ONLY, Space toggles checked state
                app.key(KeyEvent.KEYCODE_DPAD_RIGHT)
                assertEquals("Italic", focusedLabel)
                assertFalse(multiB, "Multi-choice arrows must not toggle checked state")
                app.key(KeyEvent.KEYCODE_SPACE)
                assertTrue(multiB)

                // Tab exits in one step; Shift+Tab remembers Italic (remember = true)
                app.key(KeyEvent.KEYCODE_TAB)
                assertEquals("After", focusedLabel)
                app.key(KeyEvent.KEYCODE_TAB, KeyEvent.META_SHIFT_ON)
                assertEquals("Italic", focusedLabel)
            }
    }

    @Test
    fun dropdownMenuTouchOpenUnfocusedAndKeyboardOpenFocusesFirstWithTypeaheadAndEscapeRestore() {
        var expanded by signal(false)
        val anchorRef = AnchorRef()
        val triggerInteraction = Interaction()
        val cutInteraction = Interaction()
        val pasteInteraction = Interaction()
        val clicked = ArrayList<String>()

        headless(widthDp = 360, heightDp = 420) {
                MaterialTheme {
                    Column(Modifier.fillMaxSize().padding(16.dp)) {
                        Button(
                            onClick = { expanded = true },
                            interaction = triggerInteraction,
                            modifier = Modifier.anchor(anchorRef),
                        ) {
                            Text("More")
                        }
                        DropdownMenu(
                            expanded = expanded,
                            onDismissRequest = { expanded = false },
                            anchor = anchorRef,
                        ) {
                            DropdownMenuItem(
                                text = { Text("Disabled") },
                                onClick = { clicked += "disabled" },
                                enabled = false,
                            )
                            DropdownMenuItem(
                                text = { Text("Cut") },
                                onClick = {
                                    clicked += "cut"
                                    expanded = false
                                },
                                interaction = cutInteraction,
                            )
                            DropdownMenuItem(
                                text = { Text("Paste") },
                                onClick = {
                                    clicked += "paste"
                                    expanded = false
                                },
                                interaction = pasteInteraction,
                            )
                        }
                    }
                }
            }
            .use { app ->
                // 1. Touch open leaves menu unfocused
                app.tap("More")
                assertTrue(expanded)
                assertNull(app.host.focus.focused)
                assertFalse(cutInteraction.has(Interaction.FOCUS_VISIBLE))

                app.key(KeyEvent.KEYCODE_ESCAPE)
                assertFalse(expanded)

                // 2. Keyboard open (Tab -> Enter) focuses first enabled item ("Cut")
                app.key(KeyEvent.KEYCODE_TAB)
                assertTrue(triggerInteraction.has(Interaction.FOCUS_VISIBLE))
                app.key(KeyEvent.KEYCODE_ENTER)
                assertTrue(expanded)
                assertTrue(cutInteraction.has(Interaction.FOCUS_VISIBLE))

                // Typeahead 'p' focuses Paste without clicking
                app.key(KeyEvent.KEYCODE_P)
                assertTrue(pasteInteraction.has(Interaction.FOCUS_VISIBLE))
                assertTrue(clicked.isEmpty())

                // ArrowDown wraps to Cut (skipping disabled)
                app.key(KeyEvent.KEYCODE_DPAD_DOWN)
                assertTrue(cutInteraction.has(Interaction.FOCUS_VISIBLE))

                // Escape closes menu and restores trigger focus ring
                app.key(KeyEvent.KEYCODE_ESCAPE)
                assertFalse(expanded)
                assertTrue(triggerInteraction.has(Interaction.FOCUS_VISIBLE))

                // Space re-opens, ArrowDown -> Paste, Enter invokes Paste
                app.key(KeyEvent.KEYCODE_SPACE)
                assertTrue(expanded)
                assertTrue(cutInteraction.has(Interaction.FOCUS_VISIBLE))
                app.key(KeyEvent.KEYCODE_DPAD_DOWN)
                app.key(KeyEvent.KEYCODE_ENTER)
                assertEquals(listOf("paste"), clicked)
                assertFalse(expanded)
            }
    }

    @Test
    fun navigationBarAndNavigationRailMoveFocusWithoutAutoNavigating() {
        var barSelected by signal(1)
        var railSelected by signal(0)
        var focusedLabel: String? = null

        headless(widthDp = 420, heightDp = 360) {
                MaterialTheme {
                    Row(Modifier.fillMaxSize()) {
                        NavigationRail(
                            windowInsets = false,
                            header = {
                                Button(
                                    onClick = {},
                                    modifier =
                                        Modifier.onFocusChanged {
                                            if (it) focusedLabel = "RailHeader"
                                        },
                                ) {
                                    Text("New")
                                }
                            },
                        ) {
                            NavigationRailItem(
                                selected = railSelected == 0,
                                onClick = { railSelected = 0 },
                                icon = { Text("I") },
                                label = { Text("Inbox") },
                                modifier =
                                    Modifier.onFocusChanged { if (it) focusedLabel = "Inbox" },
                            )
                            NavigationRailItem(
                                selected = railSelected == 1,
                                onClick = { railSelected = 1 },
                                icon = { Text("S") },
                                label = { Text("Sent") },
                                modifier =
                                    Modifier.onFocusChanged { if (it) focusedLabel = "Sent" },
                            )
                        }
                        Column(Modifier.fillMaxSize()) {
                            NavigationBar(navigationBarInsets = false) {
                                NavigationBarItem(
                                    selected = barSelected == 0,
                                    onClick = { barSelected = 0 },
                                    icon = { Text("H") },
                                    label = { Text("Home") },
                                    modifier =
                                        Modifier.onFocusChanged { if (it) focusedLabel = "Home" },
                                )
                                NavigationBarItem(
                                    selected = barSelected == 1,
                                    onClick = { barSelected = 1 },
                                    icon = { Text("E") },
                                    label = { Text("Explore") },
                                    modifier =
                                        Modifier.onFocusChanged {
                                            if (it) focusedLabel = "Explore"
                                        },
                                )
                                NavigationBarItem(
                                    selected = barSelected == 2,
                                    onClick = { barSelected = 2 },
                                    icon = { Text("L") },
                                    label = { Text("Library") },
                                    modifier =
                                        Modifier.onFocusChanged {
                                            if (it) focusedLabel = "Library"
                                        },
                                )
                            }
                            Button(
                                onClick = {},
                                modifier =
                                    Modifier.onFocusChanged { if (it) focusedLabel = "After" },
                            ) {
                                Text("After")
                            }
                        }
                    }
                }
            }
            .use { app ->
                // Tab 1 -> RailHeader stays its own Tab stop before the rail items
                app.key(KeyEvent.KEYCODE_TAB)
                assertEquals("RailHeader", focusedLabel)

                // Tab 2 -> Enters NavigationRail on selected Inbox
                app.key(KeyEvent.KEYCODE_TAB)
                assertEquals("Inbox", focusedLabel)
                app.key(KeyEvent.KEYCODE_DPAD_DOWN)
                assertEquals("Sent", focusedLabel)
                assertEquals(0, railSelected, "NavigationRail arrows must not auto-navigate")
                app.key(KeyEvent.KEYCODE_ENTER)
                assertEquals(1, railSelected)

                // Tab 3 -> Exits rail in one step, enters NavigationBar on selected Explore (1)
                app.key(KeyEvent.KEYCODE_TAB)
                assertEquals("Explore", focusedLabel)
                app.key(KeyEvent.KEYCODE_DPAD_RIGHT)
                assertEquals("Library", focusedLabel)
                assertEquals(1, barSelected, "NavigationBar arrows must not auto-navigate")
                app.key(KeyEvent.KEYCODE_ENTER)
                assertEquals(2, barSelected)

                // Tab 4 -> Exits NavigationBar in one step to After
                app.key(KeyEvent.KEYCODE_TAB)
                assertEquals("After", focusedLabel)
            }
    }

    @Test
    fun material3RadioButtonInsideCoreRadioGroupGetsSingleTabStopAndSelectionFollowsFocus() {
        var choice by signal(0)
        var focusedLabel: String? = null

        headless(widthDp = 360, heightDp = 240) {
                MaterialTheme {
                    Column(Modifier.fillMaxSize().padding(12.dp)) {
                        RadioGroup {
                            RadioButton(
                                selected = choice == 0,
                                onClick = { choice = 0 },
                                modifier = Modifier.onFocusChanged { if (it) focusedLabel = "R0" },
                            )
                            RadioButton(
                                selected = choice == 1,
                                onClick = { choice = 1 },
                                enabled = false,
                                modifier = Modifier.onFocusChanged { if (it) focusedLabel = "R1" },
                            )
                            RadioButton(
                                selected = choice == 2,
                                onClick = { choice = 2 },
                                modifier = Modifier.onFocusChanged { if (it) focusedLabel = "R2" },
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
                assertEquals("R0", focusedLabel)
                app.key(KeyEvent.KEYCODE_DPAD_DOWN)
                assertEquals("R2", focusedLabel)
                assertEquals(2, choice)
                app.key(KeyEvent.KEYCODE_TAB)
                assertEquals("After", focusedLabel)
            }
    }

    @Ignore(
        "Core gap: AnchorRef has no trigger-side menu open seam (e.g. Modifier.menuTrigger) to " +
            "intercept ArrowDown/ArrowUp on a closed trigger and open DropdownMenu at first/last item."
    )
    @Test
    fun dropdownMenuTriggerArrowDownOpensFirstItem() {
        var expanded by signal(false)
        val anchorRef = AnchorRef()
        val firstInteraction = Interaction()
        headless(widthDp = 360, heightDp = 300) {
                MaterialTheme {
                    Column(Modifier.fillMaxSize().padding(16.dp)) {
                        Button(onClick = { expanded = true }, modifier = Modifier.anchor(anchorRef)) {
                            Text("More")
                        }
                        DropdownMenu(
                            expanded = expanded,
                            onDismissRequest = { expanded = false },
                            anchor = anchorRef,
                        ) {
                            DropdownMenuItem(
                                text = { Text("First") },
                                onClick = {},
                                interaction = firstInteraction,
                            )
                        }
                    }
                }
            }
            .use { app ->
                app.key(KeyEvent.KEYCODE_TAB)
                app.key(KeyEvent.KEYCODE_DPAD_DOWN)
                assertTrue(expanded)
                assertTrue(firstInteraction.has(Interaction.FOCUS_VISIBLE))
            }
    }
}
