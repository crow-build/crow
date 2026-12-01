@file:OptIn(crow.signals.SignalInspection::class)

package crow.lens

import android.os.SystemClock
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeProvider
import crow.runtime.InputTransformation
import crow.runtime.TextState
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.style.Interaction
import crow.symbols.Symbols
import crow.symbols.rounded.Home
import crow.symbols.rounded.Search
import crow.ui.AnchorRef
import crow.ui.BalloonState
import crow.ui.Box
import crow.ui.Column
import crow.ui.GlassStyle
import crow.ui.Modifier
import crow.ui.PopupSide
import crow.ui.SelectionGroupState
import crow.ui.SwipeToDismissState
import crow.ui.SwipeToDismissValue
import crow.ui.Text
import crow.ui.anchor
import crow.ui.background
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.height
import crow.ui.node.LNode
import crow.ui.node.TextFieldNode
import crow.ui.node.TextNode
import crow.ui.padding
import crow.ui.size
import crow.ui.test.HeadlessApp
import crow.ui.test.headless
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlinx.coroutines.CompletableDeferred
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * TDD regression tests for local bugs and risks discovered in `crow-lens` during the design system
 * audit. Every test failed on the unmodified code and was verified via manual mutation check after
 * fixing.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LensAuditFixesTest {

    private fun collectNodes(app: HeadlessApp, predicate: (LNode) -> Boolean): List<LNode> {
        val out = ArrayList<LNode>()
        app.findAll { node ->
            if (predicate(node)) out += node
            false
        }
        return out
    }

    private fun childrenOf(app: HeadlessApp, parent: LNode): List<LNode> =
        collectNodes(app) { it.parent === parent }

    private fun a11yNodes(provider: AccessibilityNodeProvider): List<AccessibilityNodeInfo> {
        val out = ArrayList<AccessibilityNodeInfo>()
        for (id in 0..256) {
            val info = provider.createAccessibilityNodeInfo(id) ?: continue
            out += info
        }
        return out
    }

    private fun glassStyleOf(node: LNode): GlassStyle? {
        val getGlass =
            LNode::class.java.declaredMethods.firstOrNull { it.name.startsWith("getGlassSurface") }
                ?: return null
        getGlass.isAccessible = true
        val surface = getGlass.invoke(node) ?: return null
        val styleField =
            surface.javaClass.declaredFields.firstOrNull { it.type == GlassStyle::class.java }
                ?: return null
        styleField.isAccessible = true
        return styleField.get(surface) as? GlassStyle
    }

    private fun textColorOf(node: LNode): Int {
        val target = if (node is TextFieldNode) node.textNode else node
        val f = TextNode::class.java.getDeclaredField("contentColor")
        f.isAccessible = true
        return f.getInt(target)
    }

    private fun offsetXOf(node: LNode): Int {
        val m = LNode::class.java.declaredMethods.first { it.name.startsWith("getOffsetX") }
        m.isAccessible = true
        return m.invoke(node) as Int
    }

    private fun screenLeftPx(node: LNode): Int {
        var cur: LNode? = node
        var x = 0
        while (cur != null) {
            x += cur.x + offsetXOf(cur)
            cur = cur.parent
        }
        return x
    }

    private fun isDescendantOf(node: LNode, ancestor: LNode): Boolean {
        var cur = node.parent
        while (cur != null) {
            if (cur === ancestor) return true
            cur = cur.parent
        }
        return false
    }

    @Test
    fun b01_swipeToDismissRow_endToStartShowsTrailingIconAndNoRestTrayBleed() {
        val state = SwipeToDismissState()
        headless(widthDp = 360, heightDp = 120, density = 1f) {
                LensTheme {
                    SwipeToDismissRow(
                        state = state,
                        enableDismissFromStartToEnd = false,
                        enableDismissFromEndToStart = true,
                    ) {
                        Box(Modifier.fillMaxWidth().height(64.dp).background(Lens.colors.card)) {
                            Text("Message row")
                        }
                    }
                }
            }
            .use { app ->
                app.settle()
                // At rest (offset == 0f), no green archive tray should bleed behind the card.
                val restGreen = collectNodes(app) { it.background == 0xFF16A34A.toInt() }
                assertTrue(
                    restGreen.isEmpty(),
                    "SwipeToDismissRow must not paint a green Archive tray at rest",
                )

                // Swipe End-to-Start (leftward) and verify the Delete icon is aligned on the RIGHT
                // half.
                state.dismiss(SwipeToDismissValue.EndToStart)
                app.settle()
                val icons = collectNodes(app) { it.javaClass.simpleName == "IconNode" }
                assertTrue(
                    icons.isNotEmpty(),
                    "Expected trailing Delete icon during EndToStart swipe",
                )
                val iconX = screenLeftPx(icons.first())
                assertTrue(
                    iconX > 180,
                    "EndToStart Delete icon must align on the right side (x=$iconX, expected > 180)",
                )
            }
    }

    @Test
    fun b02_toastLoadingSpinner_animatesRotationOverFrames() {
        val state = ToasterState()
        val pending = CompletableDeferred<String>()
        headless(widthDp = 360, heightDp = 480, density = 1f) {
                LensTheme {
                    Box(Modifier.fillMaxSize()) {
                        Toaster(state)
                    }
                }
            }
            .use { app ->
                app.settle()
                state.promise(
                    job = pending,
                    loading = "Syncing",
                    success = { it },
                    error = { "Failed" },
                )
                app.frame(dtMillis = 16L)

                val progressNodes = collectNodes(app) { it.role == LNode.ROLE_PROGRESS }
                assertTrue(
                    progressNodes.isNotEmpty(),
                    "Loading toast should render a rotating ActivityIndicator (ROLE_PROGRESS)",
                )
                val spinner = progressNodes.first()
                val rot0 = spinner.layerProperties()[5]
                var changed = false
                repeat(20) {
                    app.frame(dtMillis = 32L)
                    if (spinner.layerProperties()[5] != rot0) changed = true
                }
                pending.cancel()
                assertTrue(
                    changed,
                    "Loading toast spinner must visibly rotate across frames (stayed at $rot0)",
                )
            }
    }

    @Test
    fun b03_lensColors_onAccentMeetsWcagAaForMintOrangeTeal() {
        var dark by signal(false)
        var accent by signal(LensColors.Mint)
        var colors: LensColors? = null
        headless {
            LensTheme(dark = dark, accent = accent) { colors = Lens.colors }
        }
            .use { app ->
                app.settle()
                val c = colors!!
                for (isDark in listOf(false, true)) {
                    dark = isDark
                    for (raw in
                        listOf(
                            LensColors.Mint,
                            LensColors.Teal,
                            0xFFEA580C.toInt(),
                            LensColors.Pink,
                        )) {
                        accent = raw
                        app.settle()
                        val ratio = crow.color.ColorContrast.wcagRatio(c.onAccent, c.accent)
                        assertTrue(
                            ratio >= crow.color.ColorContrast.WCAG_AA,
                            "onAccent on adapted 0x${raw.toUInt().toString(16)} (dark=$isDark) must meet WCAG AA, got $ratio",
                        )
                    }
                }
                // In dark mode, lightened Mint/Teal/Orange all use dark ink.
                dark = true
                accent = LensColors.Mint
                app.settle()
                assertEquals(0xFF09090B.toInt(), c.onAccent)
            }
    }

    @Test
    fun b04_stepperAndPopover_doNotClipGlassNode() {
        var count by signal(2)
        val anchorRef = AnchorRef()
        var open by signal(true)
        headless(widthDp = 360, heightDp = 480, density = 1f) {
                LensTheme {
                    Box(Modifier.fillMaxSize()) {
                        Column(Modifier.padding(16.dp)) {
                            Stepper(value = count, onValueChange = { count = it }, range = 0..5)
                            Box(Modifier.size(40.dp).anchor(anchorRef))
                        }
                        Popover(
                            expanded = open,
                            onDismissRequest = { open = false },
                            anchor = anchorRef,
                            arrow = false,
                        ) {
                            Text("Popover body")
                        }
                    }
                }
            }
            .use { app ->
                app.settle()
                val glassNodes = collectNodes(app) { glassStyleOf(it) != null }
                assertTrue(
                    glassNodes.size >= 2,
                    "Expected glass nodes for Stepper and Popover, found ${glassNodes.size}",
                )
                for (node in glassNodes) {
                    assertFalse(
                        node.isClipped,
                        "LENS.md §15 Rule 3: never chain .clip() on a .glass() node (clipped node size=${node.width}x${node.height})",
                    )
                }
            }
    }

    @Test
    fun b05_disabledGlassControls_disableGlassInteractivity() {
        val search = TextState("")
        val expanded = signal(false)
        headless(widthDp = 360, heightDp = 300, density = 1f) {
                LensTheme {
                    Column(Modifier.padding(16.dp)) {
                        Button(onClick = {}, variant = ButtonVariant.Glass, enabled = false) {
                            Text("Disabled Glass")
                        }
                        Stepper(value = 2, onValueChange = {}, range = 0..5, enabled = false)
                        SearchField(
                            state = search,
                            enabled = false,
                            expandFrom = "s",
                            expanded = expanded,
                        )
                    }
                }
            }
            .use { app ->
                app.settle()
                val glassNodes = collectNodes(app) { glassStyleOf(it) != null }
                assertEquals(3, glassNodes.size, "Expected 3 disabled glass controls")
                for (node in glassNodes) {
                    val style = glassStyleOf(node)!!
                    assertFalse(
                        style.interactive,
                        "Disabled glass control must set interactive=false (node=${node.width}x${node.height})",
                    )
                }
            }
    }

    @Test
    fun b06_checkboxAndRadioItem_singleDisabledAlphaAndUnselectedRadioDotHidden() {
        headless(widthDp = 360, heightDp = 240, density = 1f) {
                LensTheme {
                    Column(Modifier.padding(16.dp)) {
                        Checkbox(
                            checked = true,
                            onCheckedChange = {},
                            enabled = false,
                            label = "Disabled box",
                        )
                        RadioItem(
                            selected = false,
                            onClick = {},
                            enabled = false,
                            label = "Unselected radio",
                        )
                        RadioItem(
                            selected = true,
                            onClick = {},
                            enabled = false,
                            label = "Selected radio",
                        )
                    }
                }
            }
            .use { app ->
                app.settle()
                // Checkbox: outer base has alpha 0.4f; inner 18x18 indicator box must stay at alpha
                // 1.0f (not 0.4 * 0.4 = 0.16).
                val checkboxNode = collectNodes(app) { it.role == LNode.ROLE_CHECKBOX }.single()
                assertEquals(
                    0.4f,
                    checkboxNode.layerProperties()[0],
                    0.02f,
                    "Outer CheckboxBase should carry 0.4f disabled alpha",
                )
                val checkboxInner18 =
                    collectNodes(app) {
                            it.width == 18 && it.height == 18 && isDescendantOf(it, checkboxNode)
                        }
                        .single()
                assertEquals(
                    1f,
                    checkboxInner18.layerProperties()[0],
                    0.02f,
                    "Inner Checkbox box must not double-apply disabled alpha",
                )

                // Unselected disabled RadioItem: inner 8x8 dot MUST have alpha 0f (not 0.4f!).
                val radios = collectNodes(app) { it.role == LNode.ROLE_RADIO }
                assertEquals(2, radios.size)
                val unselectedDot =
                    collectNodes(app) {
                            it.width == 8 && it.height == 8 && isDescendantOf(it, radios[0])
                        }
                        .single()
                assertEquals(
                    0f,
                    unselectedDot.layerProperties()[0],
                    0.01f,
                    "Unselected disabled RadioItem dot must stay invisible (alpha=0)",
                )

                // Selected disabled RadioItem: outer base has 0.4f, inner ring & dot must stay 1.0f
                // (no triple 0.4^3 = 0.064).
                val selectedRing =
                    collectNodes(app) {
                            it.width == 18 && it.height == 18 && isDescendantOf(it, radios[1])
                        }
                        .single()
                val selectedDot =
                    collectNodes(app) {
                            it.width == 8 && it.height == 8 && isDescendantOf(it, radios[1])
                        }
                        .single()
                assertEquals(
                    1f,
                    selectedRing.layerProperties()[0],
                    0.02f,
                    "Selected disabled RadioItem ring must not double-apply alpha",
                )
                assertEquals(
                    1f,
                    selectedDot.layerProperties()[0],
                    0.02f,
                    "Selected disabled RadioItem dot must not triple-apply alpha",
                )
            }
    }

    @Test
    fun b07_tabListIndicator_alignsWithSecondTab_nonInteractiveGlass_andFiresFromEmpty() {
        val state =
            SelectionGroupState<String>(
                initialSelection = emptySet(),
                multiSelect = false,
                allowEmpty = true,
            )
        val changes = ArrayList<String>()
        headless(widthDp = 320, heightDp = 120, density = 1f) {
                LensTheme {
                    Tabs(state = state, onValueChange = { changes += it }) {
                        TabList {
                            TabTrigger(value = "first", label = "First")
                            TabTrigger(value = "second", label = "Second")
                        }
                    }
                }
            }
            .use { app ->
                app.settle()
                // Glass indicator must be non-interactive.
                val indicatorGlass = collectNodes(app) { glassStyleOf(it) != null }.single()
                assertFalse(
                    glassStyleOf(indicatorGlass)!!.interactive,
                    "TabList selection indicator pill must have interactive=false",
                )

                // Selecting from empty initial state must invoke onValueChange.
                app.tap("Second")
                app.settle()
                assertEquals(
                    listOf("second"),
                    changes,
                    "Tabs must fire onValueChange when selecting from empty initial state",
                )

                // Indicator screen X must match Second tab trigger screen X (not shifted 4dp
                // left!).
                val secondTab = collectNodes(app) { it.role == LNode.ROLE_TAB }[1]
                val tabLeft = screenLeftPx(secondTab)
                val indicatorLeft = screenLeftPx(indicatorGlass)
                assertTrue(
                    abs(tabLeft - indicatorLeft) <= 1,
                    "TabList indicator must align with Second tab (tabLeft=$tabLeft, indicatorLeft=$indicatorLeft)",
                )
            }
    }

    @Test
    fun b08_chromeGlassInk_followsLiveDarkThemeSwitch() {
        var dark by signal(false)
        val search = TextState("query")
        val balloonState = BalloonState()
        val anchorRef = AnchorRef()
        headless(widthDp = 360, heightDp = 320, density = 1f) {
                LensTheme(dark = dark) {
                    Box(Modifier.fillMaxSize()) {
                        Column(Modifier.padding(12.dp)) {
                            ToolbarTitle("Title")
                            SearchField(state = search)
                            Box(Modifier.size(40.dp).anchor(anchorRef))
                        }
                        Balloon(
                            state = balloonState,
                            anchor = anchorRef,
                            side = PopupSide.Below,
                            glass = true,
                        ) {
                            Text("Tip text")
                        }
                    }
                }
            }
            .use { app ->
                app.settle()
                balloonState.show()
                app.settle()

                // Switch live from light -> dark without PixelCopy sampling.
                dark = true
                app.settle()

                val titleNode =
                    collectNodes(app) { it is TextNode && it.text.toString() == "Title" }.single()
                val tipNode =
                    collectNodes(app) { it is TextNode && it.text.toString() == "Tip text" }
                        .single()
                val fieldNode = collectNodes(app) { it is TextFieldNode }.single()

                // Dark mode ink must be bright (high RGB), NEVER black (0xE6000000)!
                fun isLightColor(argb: Int): Boolean {
                    val r = (argb ushr 16) and 0xFF
                    val g = (argb ushr 8) and 0xFF
                    val b = argb and 0xFF
                    return r > 180 && g > 180 && b > 180
                }
                val titleColor = textColorOf(titleNode)
                val tipColor = textColorOf(tipNode)
                val fieldColor = textColorOf(fieldNode)
                assertTrue(
                    isLightColor(titleColor),
                    "ToolbarTitle ink must be light in dark mode, got 0x${titleColor.toUInt().toString(16)}",
                )
                assertTrue(
                    isLightColor(tipColor),
                    "Balloon glass ink must be light in dark mode, got 0x${tipColor.toUInt().toString(16)}",
                )
                assertTrue(
                    isLightColor(fieldColor),
                    "SearchField ink must be light in dark mode, got 0x${fieldColor.toUInt().toString(16)}",
                )
            }
    }

    @Test
    fun b09_otpInput_restoresFilterOnCleanup_skipsMountOnComplete_keepsDisabledSemantics() {
        val originalFilter = InputTransformation { _, _ -> }
        val state = TextState("1234").apply { inputTransformation = originalFilter }
        var mounted by signal(true)
        var enabled by signal(true)
        val completed = ArrayList<String>()

        headless(widthDp = 360, heightDp = 160, density = 1f) {
                LensTheme {
                    if (mounted) {
                        OtpInput(
                            state = state,
                            length = 4,
                            enabled = enabled,
                            onComplete = { completed += it },
                        )
                    }
                }
            }
            .use { app ->
                app.settle()
                // Pre-filled state must NOT trigger onComplete on mount.
                assertTrue(
                    completed.isEmpty(),
                    "OtpInput must not fire onComplete on mount for pre-filled state, got $completed",
                )

                // Disabling must keep the TextFieldNode mounted with disabled TalkBack semantics.
                enabled = false
                app.settle()
                val field = collectNodes(app) { it is TextFieldNode }.singleOrNull()
                assertNotNull(
                    field,
                    "Disabled OtpInput must keep CoreTextField mounted for disabled TalkBack semantics",
                )
                val provider = checkNotNull(app.host.accessibilityNodeProvider)
                val otpA11y =
                    a11yNodes(provider).firstOrNull {
                        it.contentDescription?.toString() == "One-time passcode"
                    }
                assertNotNull(otpA11y, "Disabled OtpInput must expose One-time passcode a11y node")
                assertFalse(
                    otpA11y.isEnabled,
                    "Disabled OtpInput a11y node must report isEnabled=false",
                )

                // Unmounting must restore the caller's original InputTransformation.
                mounted = false
                app.settle()
                assertSame(
                    originalFilter,
                    state.inputTransformation,
                    "OtpInput must restore state.inputTransformation in onCleanup",
                )
            }
    }

    @Test
    fun b10_lensProgressAndActivityIndicator_obeyLiveReducedMotion() {
        headless(widthDp = 320, heightDp = 160, density = 1f) {
                LensTheme {
                    Column(Modifier.padding(16.dp)) {
                        ProgressBar(Modifier.fillMaxWidth())
                        ActivityIndicator(size = 24.dp)
                    }
                }
            }
            .use { app ->
                app.frame(dtMillis = 16L)
                val progressNodes = collectNodes(app) { it.role == LNode.ROLE_PROGRESS }
                assertEquals(2, progressNodes.size)
                val barFill = childrenOf(app, progressNodes[0]).first()
                val spinner = progressNodes[1]

                // Advance while motion is enabled so both are mid-animation.
                repeat(10) { app.frame(dtMillis = 32L) }

                // Toggle reduced motion LIVE: both must stop animating immediately.
                app.setReducedMotion(true)
                app.frame(dtMillis = 16L)
                val barScaleAfter = barFill.layerProperties()[3]
                val barTxAfter = barFill.layerProperties()[1]
                val spinRotAfter = spinner.layerProperties()[5]

                repeat(15) { app.frame(dtMillis = 32L) }
                assertEquals(
                    barScaleAfter,
                    barFill.layerProperties()[3],
                    1e-4f,
                    "Indeterminate ProgressBar must stop on live reducedMotion=true",
                )
                assertEquals(
                    barTxAfter,
                    barFill.layerProperties()[1],
                    1e-4f,
                    "Indeterminate ProgressBar translation must freeze on live reducedMotion=true",
                )
                assertEquals(
                    spinRotAfter,
                    spinner.layerProperties()[5],
                    1e-4f,
                    "ActivityIndicator must stop rotating on live reducedMotion=true",
                )
            }
    }

    @Test
    fun b11_lensSlider_showsFocusVisibleRing() {
        var v by signal(0.5f)
        val interaction = Interaction()
        headless(widthDp = 320, heightDp = 120, density = 1f) {
                LensTheme(accent = LensColors.Blue) {
                    Slider(
                        value = v,
                        onValueChange = { v = it },
                        interaction = interaction,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
            .use { app ->
                app.settle()
                val f1 =
                    java.io.File.createTempFile("lens-slider-unfocused-", ".png").apply {
                        deleteOnExit()
                    }
                val f2 =
                    java.io.File.createTempFile("lens-slider-focused-", ".png").apply {
                        deleteOnExit()
                    }
                val unfocusedPng = app.png(f1).readBytes()

                interaction.set(Interaction.FOCUSED, true)
                interaction.set(Interaction.FOCUS_VISIBLE, true)
                app.settle()
                val focusedPng = app.png(f2).readBytes()
                f1.delete()
                f2.delete()

                assertFalse(
                    unfocusedPng.contentEquals(focusedPng),
                    "Lens Slider thumb must render accent FOCUS_VISIBLE ring like RangeSlider",
                )
            }
    }

    @Test
    fun b12_lensSwitch_thumbDoesNotUnmountOnPressRelease() {
        var checked by signal(false)
        headless(widthDp = 200, heightDp = 100, density = 1f) {
                LensTheme {
                    Switch(checked = checked, onCheckedChange = { checked = it })
                }
            }
            .use { app ->
                app.settle()
                val switchNode = collectNodes(app) { it.role == LNode.ROLE_SWITCH }.single()
                val thumbBefore = childrenOf(app, switchNode).single()

                val cx = screenLeftPx(switchNode) + switchNode.width / 2f
                val cy = switchNode.y + switchNode.height / 2f
                val downTime = SystemClock.uptimeMillis()
                app.host.dispatchTouchEvent(
                    MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, cx, cy, 0)
                )
                app.frame(dtMillis = 16L)
                val thumbDuringPress = childrenOf(app, switchNode).single()
                app.host.dispatchTouchEvent(
                    MotionEvent.obtain(downTime, downTime + 40, MotionEvent.ACTION_UP, cx, cy, 0)
                )
                app.settle()
                val thumbAfter = childrenOf(app, switchNode).single()

                assertSame(
                    thumbBefore,
                    thumbDuringPress,
                    "Switch thumb should not unmount/remount on press",
                )
                assertSame(
                    thumbBefore,
                    thumbAfter,
                    "Switch thumb should not unmount/remount on release",
                )
            }
    }

    @Test
    fun b13_toastCard_noSpuriousButtonRoleWhenNoAction() {
        val state = ToasterState()
        headless(widthDp = 360, heightDp = 480, density = 1f) {
                LensTheme {
                    Box(Modifier.fillMaxSize()) {
                        Toaster(state)
                    }
                }
            }
            .use { app ->
                app.settle()
                state.toast("Saved", duration = Duration.INFINITE)
                app.settle()
                val buttons = collectNodes(app) { it.role == LNode.ROLE_BUTTON }
                assertTrue(
                    buttons.isEmpty(),
                    "Non-action toast card must not expose spurious ROLE_BUTTON, found ${buttons.size}",
                )
            }
    }

    @Test
    fun r01_tabBarAndSegmentedControl_exposeTabRoleAndSelectedSemantics() {
        var tab by signal(1)
        var seg by signal(2)
        headless(widthDp = 360, heightDp = 200, density = 1f) {
                LensTheme {
                    Column {
                        SegmentedControl(
                            listOf("Day", "Week", "Month"),
                            selected = seg,
                            onSelect = { seg = it },
                        )
                        TabBar(
                            items =
                                listOf(
                                    TabItem("Home", Symbols.Rounded.Home),
                                    TabItem("Search", Symbols.Rounded.Search),
                                ),
                            selected = tab,
                            onSelect = { tab = it },
                        )
                    }
                }
            }
            .use { app ->
                app.settle()
                val tabNodes = collectNodes(app) { it.role == LNode.ROLE_TAB }
                assertEquals(
                    5,
                    tabNodes.size,
                    "Expected 3 SegmentedControl + 2 TabBar nodes with ROLE_TAB, got ${tabNodes.size}",
                )
                val provider = checkNotNull(app.host.accessibilityNodeProvider)
                val selectedA11y = a11yNodes(provider).filter { it.isSelected }
                assertEquals(
                    2,
                    selectedA11y.size,
                    "Expected 1 selected segment + 1 selected tab in TalkBack, got ${selectedA11y.size}",
                )
            }
    }

    @Test
    fun b19_darkModeGlassFallback_usesDarkSurfaceNotLightFrost() {
        val search = TextState("")
        headless(widthDp = 360, heightDp = 360, density = 1f) {
                LensTheme(dark = true) {
                    Column(Modifier.padding(16.dp)) {
                        Button(onClick = {}, variant = ButtonVariant.Glass) { Text("Glass") }
                        ToolbarTitle("Dark Title")
                        SearchField(state = search)
                        Tabs(defaultValue = "a") {
                            TabList {
                                TabTrigger("a", "A")
                                TabTrigger("b", "B")
                            }
                        }
                    }
                }
            }
            .use { app ->
                app.settle()
                assertTrue(
                    luminance(LensGlass.PanelDark.fallback) < 0.1f,
                    "LensGlass.PanelDark.fallback must be dark, got 0x${LensGlass.PanelDark.fallback.toUInt().toString(16)}",
                )
                val glassNodes = collectNodes(app) { glassStyleOf(it) != null }
                assertTrue(
                    glassNodes.size >= 4,
                    "Expected >= 4 glass nodes, got ${glassNodes.size}",
                )
                for (node in glassNodes) {
                    val fb = glassStyleOf(node)!!.fallback
                    assertTrue(
                        luminance(fb) < 0.15f,
                        "Dark mode glass node (${node.width}x${node.height}) must use dark fallback, not white frost 0x${fb.toUInt().toString(16)}",
                    )
                }
            }
    }

    @Test
    fun renderLensVisualFixesSnapshot() {
        val outPath = System.getenv("CROW_AUDIT_PNG_DIR") ?: return
        var dark by signal(false)
        val tabState = SelectionGroupState.single("second", allowEmpty = false)
        val sliderInteraction = Interaction()
        val swipeState = SwipeToDismissState()
        headless(widthDp = 390, heightDp = 640, density = 2f) {
                LensTheme(dark = dark, accent = LensColors.Mint) {
                    Column(
                        Modifier.fillMaxSize().background(Lens.colors.background).padding(16.dp)
                    ) {
                        Button(onClick = {}) { Text("Mint WCAG AA Dark Ink") }
                        Box(Modifier.padding(top = 12.dp)) {
                            Tabs(state = tabState) {
                                TabList {
                                    TabTrigger(value = "first", label = "First")
                                    TabTrigger(value = "second", label = "Second (Aligned)")
                                }
                            }
                        }
                        Box(Modifier.padding(top = 12.dp)) {
                            Checkbox(
                                checked = true,
                                onCheckedChange = {},
                                enabled = false,
                                label = "Disabled Checkbox (single 0.4f)",
                            )
                        }
                        Box(Modifier.padding(top = 8.dp)) {
                            RadioItem(
                                selected = false,
                                onClick = {},
                                enabled = false,
                                label = "Unselected Disabled Radio (dot hidden)",
                            )
                        }
                        Box(Modifier.padding(top = 12.dp)) {
                            Slider(
                                value = 0.5f,
                                onValueChange = {},
                                interaction = sliderInteraction,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                        Box(Modifier.padding(top = 12.dp)) {
                            ToolbarTitle("Dark-switch Chrome Title")
                        }
                        Box(Modifier.padding(top = 12.dp)) {
                            SwipeToDismissRow(state = swipeState) {
                                Box(
                                    Modifier.fillMaxWidth()
                                        .height(56.dp)
                                        .background(Lens.colors.card)
                                        .padding(16.dp)
                                ) {
                                    Text("Swipe row")
                                }
                            }
                        }
                    }
                }
            }
            .use { app ->
                app.settle()
                dark = true
                sliderInteraction.set(Interaction.FOCUSED, true)
                sliderInteraction.set(Interaction.FOCUS_VISIBLE, true)
                swipeState.dismiss(SwipeToDismissValue.EndToStart)
                app.settle()
                val dir = java.io.File(outPath).apply { mkdirs() }
                app.png(java.io.File(dir, "lens-visual-fixes.png"))
            }
    }
}
