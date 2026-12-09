package crow.ui.test

import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeProvider
import crow.runtime.For
import crow.runtime.LayoutDirection
import crow.signals.SignalInspection
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.signals.subscriberCount
import crow.style.Interaction
import crow.ui.ButtonBase
import crow.ui.Column
import crow.ui.LazyColumn
import crow.ui.LazyListState
import crow.ui.LazyRow
import crow.ui.Modifier
import crow.ui.RadioButtonBase
import crow.ui.RadioGroup
import crow.ui.RovingFocusState
import crow.ui.RovingMoveReason
import crow.ui.RovingOrientation
import crow.ui.Row
import crow.ui.SelectableItemBase
import crow.ui.SelectionGroupState
import crow.ui.Text
import crow.ui.TypeaheadState
import crow.ui.WithLayoutDirection
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.height
import crow.ui.onFocusChanged
import crow.ui.rovingFocus
import crow.ui.rovingItem
import crow.ui.size
import crow.ui.width
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Headless behavioral, accessibility, lazy-list, Unicode typeahead, and leak tests for
 * [RovingFocusState], [TypeaheadState], [Modifier.rovingFocus], [Modifier.rovingItem], and core
 * [RadioGroup] / [RadioButtonBase].
 */
@RunWith(RobolectricTestRunner::class)
class RovingFocusAndTypeaheadHeadlessTest {

    @Test
    fun singleTabStopWithRememberTrueReentersLastActiveItem() {
        val roving =
            RovingFocusState<String>(
                orientation = RovingOrientation.Horizontal,
                loop = true,
                remember = true,
            )
        val itemInteractions = List(3) { Interaction() }

        headless(widthDp = 360, heightDp = 240) {
                Column(Modifier.fillMaxSize()) {
                    ButtonBase(onClick = {}) { Text("Before") }
                    Row(Modifier.rovingFocus(roving)) {
                        ButtonBase(
                            onClick = {},
                            interaction = itemInteractions[0],
                            modifier = Modifier.rovingItem(roving, key = "a"),
                        ) {
                            Text("Alpha")
                        }
                        ButtonBase(
                            onClick = {},
                            interaction = itemInteractions[1],
                            modifier = Modifier.rovingItem(roving, key = "b"),
                        ) {
                            Text("Beta")
                        }
                        ButtonBase(
                            onClick = {},
                            interaction = itemInteractions[2],
                            modifier = Modifier.rovingItem(roving, key = "c"),
                        ) {
                            Text("Gamma")
                        }
                    }
                    ButtonBase(onClick = {}) { Text("After") }
                }
            }
            .use { app ->
                // Tab 1 -> Before
                app.key(KeyEvent.KEYCODE_TAB)
                assertNull(roving.focusedKey)

                // Tab 2 -> enters group at first item ("a") with focus visible
                app.key(KeyEvent.KEYCODE_TAB)
                assertEquals("a", roving.focusedKey)
                assertEquals("a", roving.activeKey)
                assertTrue(itemInteractions[0].has(Interaction.FOCUS_VISIBLE))

                // ArrowRight twice -> "c"
                app.key(KeyEvent.KEYCODE_DPAD_RIGHT)
                assertEquals("b", roving.focusedKey)
                app.key(KeyEvent.KEYCODE_DPAD_RIGHT)
                assertEquals("c", roving.focusedKey)
                assertTrue(itemInteractions[2].has(Interaction.FOCUS_VISIBLE))

                // Tab 3 -> leaves entire group in one step to After
                app.key(KeyEvent.KEYCODE_TAB)
                assertNull(roving.focusedKey)
                assertEquals("c", roving.activeKey)

                // Shift+Tab -> re-enters remembered item "c"
                app.key(KeyEvent.KEYCODE_TAB, KeyEvent.META_SHIFT_ON)
                assertEquals("c", roving.focusedKey)

                // Shift+Tab again -> leaves group backward to Before
                app.key(KeyEvent.KEYCODE_TAB, KeyEvent.META_SHIFT_ON)
                assertNull(roving.focusedKey)
            }
    }

    @Test
    fun rememberFalseExitsCleanlyFromNonPreferredItemAndReentersPreferred() {
        var selected by signal("b")
        val roving =
            RovingFocusState<String>(
                orientation = RovingOrientation.Horizontal,
                loop = false,
                remember = false,
                preferredKey = { selected },
            )
        var afterFocused = false

        headless(widthDp = 360, heightDp = 240) {
                Column(Modifier.fillMaxSize()) {
                    ButtonBase(onClick = {}) { Text("Before") }
                    Row(Modifier.rovingFocus(roving)) {
                        for (id in listOf("a", "b", "c")) {
                            ButtonBase(
                                onClick = { selected = id },
                                modifier = Modifier.rovingItem(roving, key = id),
                            ) {
                                Text(id.uppercase())
                            }
                        }
                    }
                    ButtonBase(
                        onClick = {},
                        modifier = Modifier.size(80.dp, 40.dp).onFocusChanged { afterFocused = it },
                    ) {
                        Text("After")
                    }
                }
            }
            .use { app ->
                app.key(KeyEvent.KEYCODE_TAB) // Before
                app.key(KeyEvent.KEYCODE_TAB) // Enters on preferred "b"
                assertEquals("b", roving.focusedKey)

                // Move focus to non-preferred "c"
                app.key(KeyEvent.KEYCODE_DPAD_RIGHT)
                assertEquals("c", roving.focusedKey)

                // Tab must exit forward to After (NOT wrap to Before or index 0)
                app.key(KeyEvent.KEYCODE_TAB)
                assertNull(roving.focusedKey)
                assertTrue(afterFocused, "Tab from non-preferred item must exit forward to After")

                // Shift+Tab re-enters on preferred "b", not "c"
                app.key(KeyEvent.KEYCODE_TAB, KeyEvent.META_SHIFT_ON)
                assertEquals("b", roving.focusedKey)
            }
    }

    @Test
    fun allDisabledGroupIsSkippedByTabAndUnselectedRememberFalseUsesEntryDirection() {
        val disabledGroup = RovingFocusState<String>(orientation = RovingOrientation.Horizontal)
        val unselectedGroup =
            RovingFocusState<String>(
                orientation = RovingOrientation.Horizontal,
                remember = false,
            )

        headless(widthDp = 360, heightDp = 240) {
                Column(Modifier.fillMaxSize()) {
                    ButtonBase(onClick = {}) { Text("Before") }
                    Row(Modifier.rovingFocus(disabledGroup)) {
                        ButtonBase(
                            onClick = {},
                            enabled = false,
                            modifier = Modifier.rovingItem(disabledGroup, key = "d1"),
                        ) {
                            Text("D1")
                        }
                        ButtonBase(
                            onClick = {},
                            enabled = false,
                            modifier = Modifier.rovingItem(disabledGroup, key = "d2"),
                        ) {
                            Text("D2")
                        }
                    }
                    Row(Modifier.rovingFocus(unselectedGroup)) {
                        ButtonBase(
                            onClick = {},
                            modifier = Modifier.rovingItem(unselectedGroup, key = "u1"),
                        ) {
                            Text("U1")
                        }
                        ButtonBase(
                            onClick = {},
                            modifier = Modifier.rovingItem(unselectedGroup, key = "u2"),
                        ) {
                            Text("U2")
                        }
                    }
                    ButtonBase(onClick = {}) { Text("After") }
                }
            }
            .use { app ->
                app.key(KeyEvent.KEYCODE_TAB) // Before
                // Skips all-disabled group -> lands on first item of unselectedGroup ("u1")
                app.key(KeyEvent.KEYCODE_TAB)
                assertNull(disabledGroup.focusedKey)
                assertEquals("u1", unselectedGroup.focusedKey)

                app.key(KeyEvent.KEYCODE_TAB) // After
                assertNull(unselectedGroup.focusedKey)

                // Shift+Tab into unselected remember=false group lands on last item ("u2")
                app.key(KeyEvent.KEYCODE_TAB, KeyEvent.META_SHIFT_ON)
                assertEquals("u2", unselectedGroup.focusedKey)
            }
    }

    @Test
    fun rtlMirrorsHorizontalArrowsAndModifierKeysAreIgnored() {
        val horizontal =
            RovingFocusState<Int>(
                orientation = RovingOrientation.Horizontal,
                loop = false,
            )
        val vertical =
            RovingFocusState<Int>(
                orientation = RovingOrientation.Vertical,
                loop = false,
            )
        val interactions = List(3) { Interaction() }

        headless(widthDp = 360, heightDp = 240) {
                WithLayoutDirection(LayoutDirection.Rtl) {
                    Column(Modifier.fillMaxSize()) {
                        Row(Modifier.rovingFocus(horizontal)) {
                            for (i in 0 until 3) {
                                ButtonBase(
                                    onClick = {},
                                    interaction = interactions[i],
                                    modifier = Modifier.rovingItem(horizontal, key = i),
                                ) {
                                    Text("H$i")
                                }
                            }
                        }
                        Column(Modifier.rovingFocus(vertical)) {
                            for (i in 0 until 2) {
                                ButtonBase(
                                    onClick = {},
                                    modifier = Modifier.rovingItem(vertical, key = i),
                                ) {
                                    Text("V$i")
                                }
                            }
                        }
                    }
                }
            }
            .use { app ->
                // Programmatic focus does NOT set FOCUS_VISIBLE
                assertTrue(horizontal.focus(0, fromKeyboard = false))
                app.frame(0L)
                assertEquals(0, horizontal.focusedKey)
                assertFalse(interactions[0].has(Interaction.FOCUS_VISIBLE))

                // In RTL, DPAD_LEFT advances forward (0 -> 1 -> 2), and stops at edge (loop=false)
                app.key(KeyEvent.KEYCODE_DPAD_LEFT)
                assertEquals(1, horizontal.focusedKey)
                assertTrue(interactions[1].has(Interaction.FOCUS_VISIBLE))

                // Ctrl+DPAD_LEFT must be ignored
                app.key(KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.META_CTRL_ON)
                assertEquals(1, horizontal.focusedKey)

                // Vertical arrow in horizontal group is ignored
                app.key(KeyEvent.KEYCODE_DPAD_DOWN)
                assertEquals(1, horizontal.focusedKey)

                app.key(KeyEvent.KEYCODE_DPAD_LEFT)
                assertEquals(2, horizontal.focusedKey)
                app.key(KeyEvent.KEYCODE_DPAD_LEFT)
                assertEquals(2, horizontal.focusedKey) // boundary

                // DPAD_RIGHT retreats in RTL (2 -> 1)
                app.key(KeyEvent.KEYCODE_DPAD_RIGHT)
                assertEquals(1, horizontal.focusedKey)

                // Home / End always go to logical first / last
                app.key(KeyEvent.KEYCODE_MOVE_END)
                assertEquals(2, horizontal.focusedKey)
                app.key(KeyEvent.KEYCODE_MOVE_HOME)
                assertEquals(0, horizontal.focusedKey)

                // Vertical group is NOT mirrored by RTL
                app.key(KeyEvent.KEYCODE_TAB)
                assertEquals(0, vertical.focusedKey)
                app.key(KeyEvent.KEYCODE_DPAD_DOWN)
                assertEquals(1, vertical.focusedKey)
                app.key(KeyEvent.KEYCODE_DPAD_UP)
                assertEquals(0, vertical.focusedKey)
            }
    }

    @Test
    fun skipsDisabledAndRecoversFocusWhenFocusedItemDisablesOrUnmounts() {
        var secondEnabled by signal(true)
        var showThird by signal(true)
        val reasons = ArrayList<Pair<String, RovingMoveReason>>()
        val roving =
            RovingFocusState<String>(
                orientation = RovingOrientation.Vertical,
                loop = true,
                onMove = { key, reason -> reasons += key to reason },
            )
        val interactions = List(4) { Interaction() }

        headless(widthDp = 360, heightDp = 300) {
                Column(Modifier.rovingFocus(roving)) {
                    ButtonBase(
                        onClick = {},
                        enabled = false,
                        interaction = interactions[0],
                        modifier = Modifier.rovingItem(roving, key = "first"),
                    ) {
                        Text("First")
                    }
                    ButtonBase(
                        onClick = {},
                        enabled = secondEnabled,
                        interaction = interactions[1],
                        modifier = Modifier.rovingItem(roving, key = "second"),
                    ) {
                        Text("Second")
                    }
                    if (showThird) {
                        ButtonBase(
                            onClick = {},
                            interaction = interactions[2],
                            modifier = Modifier.rovingItem(roving, key = "third"),
                        ) {
                            Text("Third")
                        }
                    }
                    ButtonBase(
                        onClick = {},
                        interaction = interactions[3],
                        modifier = Modifier.rovingItem(roving, key = "fourth"),
                    ) {
                        Text("Fourth")
                    }
                }
            }
            .use { app ->
                // Tab enters on first enabled item ("second", skipping disabled "first")
                app.key(KeyEvent.KEYCODE_TAB)
                assertEquals("second", roving.focusedKey)
                assertTrue(interactions[1].has(Interaction.FOCUS_VISIBLE))

                // Home skips disabled "first" -> stays on "second"
                app.key(KeyEvent.KEYCODE_MOVE_HOME)
                assertEquals("second", roving.focusedKey)

                // Disabling focused "second" recovers focus to "third" preserving FOCUS_VISIBLE
                secondEnabled = false
                app.frame(0L)
                assertEquals("third", roving.focusedKey)
                assertTrue(interactions[2].has(Interaction.FOCUS_VISIBLE))
                assertEquals("third" to RovingMoveReason.Recovery, reasons.last())

                // Unmounting focused "third" recovers focus to "fourth" preserving FOCUS_VISIBLE
                showThird = false
                app.frame(0L)
                assertEquals("fourth", roving.focusedKey)
                assertTrue(interactions[3].has(Interaction.FOCUS_VISIBLE))
                assertEquals("fourth" to RovingMoveReason.Recovery, reasons.last())
            }
    }

    @Test
    fun selectionFollowsFocusAndManualActivationWorkAsSpecified() {
        val autoSelection = SelectionGroupState<String>()
        val autoRoving =
            RovingFocusState<String>(
                orientation = RovingOrientation.Horizontal,
                loop = true,
                selectionFollowsFocus = true,
            )
        val manualSelection = SelectionGroupState<String>()
        val manualRoving =
            RovingFocusState<String>(
                orientation = RovingOrientation.Horizontal,
                loop = true,
                selectionFollowsFocus = false,
            )

        headless(widthDp = 360, heightDp = 240) {
                Column(Modifier.fillMaxSize()) {
                    Row(Modifier.rovingFocus(autoRoving)) {
                        for (id in listOf("one", "two", "three")) {
                            SelectableItemBase(
                                item = id,
                                state = autoSelection,
                                modifier = Modifier.rovingItem(autoRoving, key = id),
                            ) {
                                Text("Auto $id")
                            }
                        }
                    }
                    Row(Modifier.rovingFocus(manualRoving)) {
                        for (id in listOf("x", "y")) {
                            SelectableItemBase(
                                item = id,
                                state = manualSelection,
                                modifier = Modifier.rovingItem(manualRoving, key = id),
                            ) {
                                Text("Manual $id")
                            }
                        }
                    }
                }
            }
            .use { app ->
                // Tab entry into auto group must NOT auto-select
                app.key(KeyEvent.KEYCODE_TAB)
                assertEquals("one", autoRoving.focusedKey)
                assertNull(autoSelection.selectedItem.value)

                // ArrowRight moves focus AND selects "two"
                app.key(KeyEvent.KEYCODE_DPAD_RIGHT)
                assertEquals("two", autoRoving.focusedKey)
                assertEquals("two", autoSelection.selectedItem.value)

                // Tab to manual group -> ArrowRight moves focus only, Enter selects
                app.key(KeyEvent.KEYCODE_TAB)
                assertEquals("x", manualRoving.focusedKey)
                assertNull(manualSelection.selectedItem.value)

                app.key(KeyEvent.KEYCODE_DPAD_RIGHT)
                assertEquals("y", manualRoving.focusedKey)
                assertNull(manualSelection.selectedItem.value)

                app.key(KeyEvent.KEYCODE_ENTER)
                assertEquals("y", manualSelection.selectedItem.value)
            }
    }

    @Test
    fun coreRadioGroupProvidesSingleTabStopArrowsRtlSelectionAndTypeahead() {
        var choice by signal("small")
        var focusedLabel: String? = null

        headless(widthDp = 360, heightDp = 300) {
                Column(Modifier.fillMaxSize()) {
                    ButtonBase(
                        onClick = {},
                        modifier = Modifier.onFocusChanged { if (it) focusedLabel = "Before" },
                    ) {
                        Text("Before")
                    }
                    RadioGroup {
                        RadioButtonBase(
                            selected = choice == "small",
                            onClick = { choice = "small" },
                            modifier = Modifier.onFocusChanged { if (it) focusedLabel = "Small" },
                        ) {
                            Text("Small")
                        }
                        RadioButtonBase(
                            selected = choice == "medium",
                            onClick = { choice = "medium" },
                            enabled = false,
                            modifier = Modifier.onFocusChanged { if (it) focusedLabel = "Medium" },
                        ) {
                            Text("Medium")
                        }
                        RadioButtonBase(
                            selected = choice == "large",
                            onClick = { choice = "large" },
                            modifier = Modifier.onFocusChanged { if (it) focusedLabel = "Large" },
                        ) {
                            Text("Large")
                        }
                    }
                    ButtonBase(
                        onClick = {},
                        modifier = Modifier.onFocusChanged { if (it) focusedLabel = "After" },
                    ) {
                        Text("After")
                    }
                }
            }
            .use { app ->
                app.key(KeyEvent.KEYCODE_TAB) // Before
                assertEquals("Before", focusedLabel)
                app.key(KeyEvent.KEYCODE_TAB) // Enters RadioGroup on selected "Small"
                assertEquals("Small", focusedLabel)

                // ArrowDown skips disabled "Medium", moves to and selects "Large"
                app.key(KeyEvent.KEYCODE_DPAD_DOWN)
                assertEquals("large", choice)
                assertEquals("Large", focusedLabel)

                // ArrowDown wraps to "Small" and selects it
                app.key(KeyEvent.KEYCODE_DPAD_DOWN)
                assertEquals("small", choice)
                assertEquals("Small", focusedLabel)

                // Typeahead 'L' jumps to and selects "Large"
                app.key(KeyEvent.KEYCODE_L)
                assertEquals("large", choice)
                assertEquals("Large", focusedLabel)

                // Tab exits RadioGroup in one step to After
                app.key(KeyEvent.KEYCODE_TAB)
                assertEquals("After", focusedLabel)
            }
    }

    @Test
    fun typeaheadSpaceRuleAndUnicodeKeyCharWorkThroughCrowView() {
        var now = 0L
        val ta = TypeaheadState(timeoutMillis = 500L, clock = { now })
        val roving =
            RovingFocusState<String>(
                orientation = RovingOrientation.Vertical,
                typeahead = ta,
            )
        var saveClicks = 0
        var saveAsClicks = 0

        headless(widthDp = 360, heightDp = 360) {
                Column(Modifier.rovingFocus(roving)) {
                    ButtonBase(
                        onClick = { saveClicks++ },
                        modifier = Modifier.rovingItem(roving, key = "save"),
                    ) {
                        Text("Save")
                    }
                    ButtonBase(
                        onClick = { saveAsClicks++ },
                        modifier = Modifier.rovingItem(roving, key = "save_as"),
                    ) {
                        Text("Save as")
                    }
                    ButtonBase(
                        onClick = {},
                        modifier = Modifier.rovingItem(roving, key = "persian"),
                    ) {
                        Text("تنظیمات")
                    }
                    ButtonBase(
                        onClick = {},
                        modifier = Modifier.rovingItem(roving, key = "eclair"),
                    ) {
                        Text("Éclair")
                    }
                    ButtonBase(
                        onClick = {},
                        modifier = Modifier.rovingItem(roving, key = "cjk"),
                    ) {
                        Text("設定")
                    }
                    ButtonBase(
                        onClick = {},
                        modifier = Modifier.rovingItem(roving, key = "kana"),
                    ) {
                        Text("がっこう")
                    }
                }
            }
            .use { app ->
                app.key(KeyEvent.KEYCODE_TAB)
                assertEquals("save", roving.focusedKey)

                // Idle Space activates "Save"
                app.key(KeyEvent.KEYCODE_SPACE)
                assertEquals(1, saveClicks)

                // Start typeahead "save" -> Space continues query -> "a" lands on "Save as"
                // WITHOUT firing an extra click on "Save"
                app.key(KeyEvent.KEYCODE_S)
                now += 50L
                app.key(KeyEvent.KEYCODE_A)
                now += 50L
                app.key(KeyEvent.KEYCODE_V)
                now += 50L
                app.key(KeyEvent.KEYCODE_E)
                now += 50L
                app.key(KeyEvent.KEYCODE_SPACE)
                assertEquals(1, saveClicks, "Space during active typeahead must not click item")
                assertEquals("save_as", roving.focusedKey)
                now += 50L
                app.key(KeyEvent.KEYCODE_A)
                assertEquals("save_as", roving.focusedKey)

                // Expire buffer (> 500 ms) so Space activates "Save as"
                now += 600L
                app.key(KeyEvent.KEYCODE_SPACE)
                assertEquals(1, saveAsClicks)

                // Non-ASCII Unicode characters via CrowView.onKeyMultiple (keyChar)
                now += 600L
                app.keyChar("تنظيم")
                assertEquals("persian", roving.focusedKey)

                now += 600L
                app.keyChar("e")
                assertEquals("eclair", roving.focusedKey)

                now += 600L
                app.keyChar("設")
                assertEquals("cjk", roving.focusedKey)

                now += 600L
                app.keyChar("が")
                assertEquals("kana", roving.focusedKey)
            }
    }

    @Test
    fun lazyColumnAndLazyRowScrollUncomposedTargetsAndSentinelReentry() {
        var now = 0L
        val items = List(100) { i -> "Item %02d".format(i) }
        val listState = LazyListState()
        val roving =
            RovingFocusState<Int>(
                orientation = RovingOrientation.Vertical,
                loop = false,
                remember = true,
                typeahead = TypeaheadState(clock = { now }),
            )

        headless(widthDp = 320, heightDp = 240) {
                Column(Modifier.fillMaxSize()) {
                    ButtonBase(onClick = {}, modifier = Modifier.height(32.dp)) { Text("Before") }
                    LazyColumn(
                        state = listState,
                        modifier =
                            Modifier.fillMaxWidth()
                                .height(160.dp)
                                .rovingFocus(
                                    state = roving,
                                    lazyListState = listState,
                                    count = { items.size },
                                    keyAt = { it },
                                    enabledAt = { it != 98 },
                                    labelAt = { items[it] },
                                ),
                    ) {
                        items(items.size, key = { it }) { i ->
                            ButtonBase(
                                onClick = {},
                                enabled = i != 98,
                                modifier =
                                    Modifier.fillMaxWidth()
                                        .height(32.dp)
                                        .rovingItem(roving, key = i, label = { items[i] }),
                            ) {
                                Text(items[i])
                            }
                        }
                    }
                    ButtonBase(onClick = {}, modifier = Modifier.height(32.dp)) { Text("After") }
                }
            }
            .use { app ->
                app.key(KeyEvent.KEYCODE_TAB) // Before
                app.key(KeyEvent.KEYCODE_TAB) // Enters LazyColumn at item 0
                assertEquals(0, roving.focusedKey)
                assertTrue(listState.layoutInfo.visibleItems.size < 20, "List must be virtualized")

                // End jumps to uncomposed item 99, scrolls it into view, and focuses it same frame
                app.key(KeyEvent.KEYCODE_MOVE_END)
                assertEquals(99, roving.activeKey)
                assertEquals(99, roving.focusedKey)
                assertNotNull(app.host.focus.focused)

                // ArrowUp from 99 skips disabled 98 -> lands on 97
                app.key(KeyEvent.KEYCODE_DPAD_UP)
                assertEquals(97, roving.focusedKey)

                // Typeahead jumps to uncomposed item 42 ("Item 42")
                app.keyChar("item 42")
                assertEquals(42, roving.focusedKey)

                // Scroll away so item 42 is recycled, Tab out to After, then Shift+Tab back in:
                // sentinel must scroll item 42 back into view and focus it!
                listState.scrollToItem(0)
                app.frame(0L)
                assertEquals(42, roving.activeKey)

                // Tab from outside into the LazyColumn re-enters remembered item 42 via sentinel
                app.host.focus.clearFocus()
                app.key(KeyEvent.KEYCODE_TAB) // Before
                app.key(KeyEvent.KEYCODE_TAB) // Sentinel scrolls back to 42 and focuses it
                assertEquals(42, roving.focusedKey)
                assertNotNull(app.host.focus.focused)
            }

        // LazyRow horizontal RTL sanity check
        val rowState = LazyListState()
        val rowRoving = RovingFocusState<Int>(orientation = RovingOrientation.Horizontal)
        headless(widthDp = 240, heightDp = 120) {
                WithLayoutDirection(LayoutDirection.Rtl) {
                    LazyRow(
                        state = rowState,
                        modifier =
                            Modifier.fillMaxWidth()
                                .height(60.dp)
                                .rovingFocus(
                                    state = rowRoving,
                                    lazyListState = rowState,
                                    count = { 30 },
                                    keyAt = { it },
                                    labelAt = { "Col $it" },
                                ),
                    ) {
                        items(30, key = { it }) { i ->
                            ButtonBase(
                                onClick = {},
                                modifier =
                                    Modifier.width(60.dp)
                                        .height(48.dp)
                                        .rovingItem(rowRoving, key = i, label = { "Col $i" }),
                            ) {
                                Text("Col $i")
                            }
                        }
                    }
                }
            }
            .use { app ->
                app.key(KeyEvent.KEYCODE_TAB)
                assertEquals(0, rowRoving.focusedKey)
                // RTL: DPAD_LEFT advances to 1
                app.key(KeyEvent.KEYCODE_DPAD_LEFT)
                assertEquals(1, rowRoving.focusedKey)
                // End jumps to uncomposed item 29
                app.key(KeyEvent.KEYCODE_MOVE_END)
                assertEquals(29, rowRoving.focusedKey)
            }
    }

    @Test
    fun talkBackDoesNotFightRovingFocusAndAllItemsStayAccessible() {
        var choice by signal("first")
        var focusedLabel: String? = null

        headless(widthDp = 360, heightDp = 240) {
                RadioGroup {
                    RadioButtonBase(
                        selected = choice == "first",
                        onClick = { choice = "first" },
                        modifier = Modifier.onFocusChanged { if (it) focusedLabel = "First" },
                    ) {
                        Text("First")
                    }
                    RadioButtonBase(
                        selected = choice == "second",
                        onClick = { choice = "second" },
                        modifier = Modifier.onFocusChanged { if (it) focusedLabel = "Second" },
                    ) {
                        Text("Second")
                    }
                    RadioButtonBase(
                        selected = choice == "third",
                        onClick = { choice = "third" },
                        modifier = Modifier.onFocusChanged { if (it) focusedLabel = "Third" },
                    ) {
                        Text("Third")
                    }
                }
            }
            .use { app ->
                val provider = checkNotNull(app.host.accessibilityNodeProvider)
                assertNotNull(
                    provider.createAccessibilityNodeInfo(AccessibilityNodeProvider.HOST_VIEW_ID)
                )
                // Virtual ids come from a process-wide counter, so walk the tree from the host.
                val virtualIdsByText = LinkedHashMap<String, Int>()
                val getChildId =
                    AccessibilityNodeInfo::class
                        .java
                        .getMethod("getChildId", Int::class.javaPrimitiveType)
                fun walk(id: Int) {
                    val info = provider.createAccessibilityNodeInfo(id) ?: return
                    info.text?.toString()?.let { virtualIdsByText[it] = id }
                    for (i in 0 until info.childCount) {
                        val child = ((getChildId.invoke(info, i) as Long) shr 32).toInt()
                        if (child != AccessibilityNodeProvider.HOST_VIEW_ID) walk(child)
                    }
                }
                walk(AccessibilityNodeProvider.HOST_VIEW_ID)

                val firstId = checkNotNull(virtualIdsByText["First"])
                val secondId = checkNotNull(virtualIdsByText["Second"])
                val thirdId = checkNotNull(virtualIdsByText["Third"])

                val secondInfo = checkNotNull(provider.createAccessibilityNodeInfo(secondId))
                assertTrue(secondInfo.isFocusable, "Inactive roving item must stay a11y focusable")
                assertTrue(
                    secondInfo.actionList.any {
                        it.id == AccessibilityNodeInfo.ACTION_FOCUS
                    }
                )

                // TalkBack places accessibility focus on "Second": must NOT change input focus or
                // trigger selectionFollowsFocus
                assertTrue(
                    provider.performAction(
                        secondId,
                        AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS,
                        null,
                    )
                )
                assertEquals("first", choice, "TalkBack a11y focus must not change radio selection")
                assertNull(app.host.focus.focused, "TalkBack a11y focus must not move input focus")

                // Keyboard navigation moves input focus without stealing TalkBack a11y focus
                app.key(KeyEvent.KEYCODE_TAB)
                assertEquals("First", focusedLabel)
                app.key(KeyEvent.KEYCODE_DPAD_DOWN)
                assertEquals("Second", focusedLabel)
                app.key(KeyEvent.KEYCODE_DPAD_DOWN)
                assertEquals("Third", focusedLabel)

                // Accessibility focus stayed on "Second" (never stolen to "Third")
                val secondAfter = checkNotNull(provider.createAccessibilityNodeInfo(secondId))
                val thirdAfter = checkNotNull(provider.createAccessibilityNodeInfo(thirdId))
                assertTrue(secondAfter.isAccessibilityFocused)
                assertFalse(thirdAfter.isAccessibilityFocused)
                assertTrue(thirdAfter.isFocused)
                assertTrue(firstId > 0)
            }
    }

    @OptIn(SignalInspection::class)
    @Test
    fun disposingRovingGroupLeavesZeroReactiveSubscribers() {
        val enabledSignal = signal(true)
        var mounted by signal(true)
        val roving =
            RovingFocusState<String>(
                orientation = RovingOrientation.Horizontal,
                typeahead = TypeaheadState(),
            )

        headless(widthDp = 320, heightDp = 200) {
                if (mounted) {
                    Row(Modifier.rovingFocus(roving)) {
                        For(listOf("a", "b", "c"), key = { it }) { id ->
                            ButtonBase(
                                onClick = {},
                                enabled = enabledSignal.value,
                                modifier =
                                    Modifier.rovingItem(
                                        state = roving,
                                        key = id,
                                        enabled = { enabledSignal.value },
                                    ),
                            ) {
                                Text(id)
                            }
                        }
                    }
                }
            }
            .use { app ->
                assertTrue(subscriberCount(enabledSignal) > 0)
                app.key(KeyEvent.KEYCODE_TAB)
                assertEquals("a", roving.focusedKey)

                mounted = false
                app.frame(0L)
                assertEquals(
                    0,
                    subscriberCount(enabledSignal),
                    "Disposing roving group must not leak",
                )
                assertNull(app.host.focus.focused)
            }
    }
}
