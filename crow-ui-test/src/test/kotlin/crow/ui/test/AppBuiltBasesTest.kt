package crow.ui.test

import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeProvider
import crow.runtime.LayoutDirection
import crow.runtime.Once
import crow.runtime.Ui
import crow.signals.derived
import crow.signals.getValue
import crow.signals.renderEffect
import crow.signals.setValue
import crow.signals.signal
import crow.signals.untrack
import crow.style.Interaction
import crow.style.Style
import crow.style.contentColor
import crow.style.style
import crow.ui.Alignment
import crow.ui.AnchorRef
import crow.ui.Box
import crow.ui.CheckboxBase
import crow.ui.Column
import crow.ui.DraggableState
import crow.ui.DrawScope
import crow.ui.FontWeight
import crow.ui.Indication
import crow.ui.InteractionState
import crow.ui.KeyCodes
import crow.ui.LocalContentColor
import crow.ui.LocalIndication
import crow.ui.LocalTextStyle
import crow.ui.Modifier
import crow.ui.ModifierScope
import crow.ui.Offset
import crow.ui.Orientation
import crow.ui.SliderBase
import crow.ui.Text
import crow.ui.TextStyle
import crow.ui.ToggleBase
import crow.ui.TooltipBase
import crow.ui.TooltipState
import crow.ui.Unspecified
import crow.ui.WithLayoutDirection
import crow.ui.anchor
import crow.ui.clickable
import crow.ui.combinedClickable
import crow.ui.contentDescription
import crow.ui.custom
import crow.ui.defaultIndication
import crow.ui.dp
import crow.ui.draggable
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.focusable
import crow.ui.height
import crow.ui.indication
import crow.ui.interaction
import crow.ui.node.LNode
import crow.ui.offset
import crow.ui.onFocusVisibleChanged
import crow.ui.onHoverChanged
import crow.ui.onKeyEvent
import crow.ui.onLongPress
import crow.ui.onSizeChanged
import crow.ui.padding
import crow.ui.rangeSemantics
import crow.ui.semantics
import crow.ui.size
import crow.ui.tooltipTrigger
import crow.ui.width
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Proves that an external module (which can see only `crow-ui`'s public API) can build equivalents
 * of core's unstyled `*Base` components with matching TalkBack node info and behavior:
 * - checkbox (like [CheckboxBase]);
 * - tab (selected, like [ToggleBase] with [LNode.ROLE_TAB]);
 * - clickable tooltip trigger (long press, hover, keyboard focus);
 * - slider track reading width, density, and RTL through [Modifier.custom].
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AppBuiltBasesTest {

    private fun a11yNodes(provider: AccessibilityNodeProvider): List<AccessibilityNodeInfo> {
        val out = ArrayList<AccessibilityNodeInfo>()
        val getChildId =
            AccessibilityNodeInfo::class.java.getMethod("getChildId", Int::class.javaPrimitiveType)
        fun walk(virtualId: Int) {
            val info = provider.createAccessibilityNodeInfo(virtualId) ?: return
            if (virtualId != AccessibilityNodeProvider.HOST_VIEW_ID) out += info
            for (i in 0 until info.childCount) {
                val packed = getChildId.invoke(info, i) as Long
                val childVirtualId = (packed shr 32).toInt()
                if (childVirtualId != AccessibilityNodeProvider.HOST_VIEW_ID) walk(childVirtualId)
            }
        }
        walk(AccessibilityNodeProvider.HOST_VIEW_ID)
        return out
    }

    private fun findA11yByDesc(app: HeadlessApp, desc: String): AccessibilityNodeInfo =
        checkNotNull(
            a11yNodes(checkNotNull(app.host.accessibilityNodeProvider)).firstOrNull {
                it.contentDescription?.toString() == desc
            },
            { "No accessibility node with contentDescription=\"$desc\"" },
        )

    private fun findA11yByText(app: HeadlessApp, text: String): AccessibilityNodeInfo =
        checkNotNull(
            a11yNodes(checkNotNull(app.host.accessibilityNodeProvider)).firstOrNull {
                it.text?.toString() == text
            },
            { "No accessibility node with text=\"$text\"" },
        )

    @Ui
    private fun AppCheckbox(
        checked: Boolean,
        @Once onCheckedChange: (Boolean) -> Unit,
        @Once modifier: Modifier = Modifier,
        @Once style: Style = Style.None,
        enabled: Boolean = true,
        @Once interaction: Interaction = Interaction(),
        content: @Ui () -> Unit = {},
    ) {
        fun setEnabled(on: Boolean) {
            interaction.set(Interaction.DISABLED, !on)
            if (!on) {
                interaction.set(Interaction.PRESSED, false)
                interaction.set(Interaction.HOVERED, false)
            }
        }
        setEnabled(untrack { enabled })
        renderEffect({ enabled }) { on, prev -> if (prev != null) setEnabled(on) }
        interaction.set(Interaction.SELECTED, untrack { checked })
        renderEffect({ checked }) { on, prev ->
            if (prev != null) interaction.set(Interaction.SELECTED, on)
        }

        val styleContentColor = style.contentColor(interaction)
        val parentContentColor = LocalContentColor.current
        val contentColor =
            if (parentContentColor == null) {
                styleContentColor
            } else {
                derived {
                    val c = styleContentColor.value
                    if (c != Unspecified) c else parentContentColor.value
                }
            }
        val textStyle = style.textStyle
        val fallbackIndication = LocalIndication.current
        LocalContentColor(contentColor) {
            Box(
                modifier
                    .interaction(interaction)
                    .clickable {
                        if (!interaction.has(Interaction.DISABLED)) onCheckedChange(!checked)
                    }
                    .semantics {
                        role = LNode.ROLE_CHECKBOX
                        checked { checked }
                    }
                    .let {
                        if (fallbackIndication != null)
                            it.defaultIndication(interaction, fallbackIndication)
                        else it
                    }
                    .style(style, interaction),
                contentAlignment = Alignment.Center,
            ) {
                if (textStyle != null) LocalTextStyle(textStyle) { content() } else content()
            }
        }
    }

    @Ui
    private fun AppTab(
        selected: Boolean,
        @Once onSelect: () -> Unit,
        @Once modifier: Modifier = Modifier,
        @Once style: Style = Style.None,
        @Once interaction: Interaction = Interaction(),
        content: @Ui () -> Unit = {},
    ) {
        interaction.set(Interaction.SELECTED, untrack { selected })
        renderEffect({ selected }) { on, prev ->
            if (prev != null) interaction.set(Interaction.SELECTED, on)
        }
        val textStyle = style.textStyle
        val fallbackIndication = LocalIndication.current
        Box(
            modifier
                .interaction(interaction)
                .clickable { onSelect() }
                .semantics {
                    role = LNode.ROLE_TAB
                    selected { selected }
                }
                .let {
                    if (fallbackIndication != null)
                        it.defaultIndication(interaction, fallbackIndication)
                    else it
                }
                .style(style, interaction),
            contentAlignment = Alignment.Center,
        ) {
            if (textStyle != null) LocalTextStyle(textStyle) { content() } else content()
        }
    }

    private fun Modifier.appAdditiveTooltipTrigger(state: TooltipState): Modifier = custom {
        var hovered = false
        var keyboardFocused = false
        apply(
            Modifier.onLongPress { state.show(persistent = false) }
                .focusable()
                .onHoverChanged { isHovered ->
                    if (isHovered == hovered) return@onHoverChanged
                    hovered = isHovered
                    if (isHovered) {
                        state.show(persistent = true)
                    } else if (!keyboardFocused) {
                        state.dismiss()
                    }
                }
                .onFocusVisibleChanged { active ->
                    if (active == keyboardFocused) return@onFocusVisibleChanged
                    keyboardFocused = active
                    if (active) {
                        state.show(persistent = true)
                    } else if (!hovered) {
                        state.dismiss()
                    }
                }
        )
        onDetach {
            if (hovered || keyboardFocused) {
                hovered = false
                keyboardFocused = false
                state.dismiss()
            }
        }
    }

    private fun Modifier.appTooltipTrigger(
        state: TooltipState,
        interaction: Interaction,
        onClick: () -> Unit,
    ): Modifier =
        this.interaction(interaction)
            .combinedClickable(
                onLongClick = { state.show(persistent = false) },
                onClick = onClick,
            )
            .custom {
                var active = false
                renderEffect({
                    interaction.has(Interaction.HOVERED) ||
                        interaction.has(Interaction.FOCUS_VISIBLE)
                }) { now, _ ->
                    if (now == active) return@renderEffect
                    active = now
                    if (now) state.show(persistent = true) else state.dismiss()
                }
                onDetach {
                    if (active) {
                        active = false
                        state.dismiss()
                    }
                }
            }

    @Ui
    private fun AppSliderTrack(
        value: Float,
        @Once onValueChange: (Float) -> Unit,
        @Once modifier: Modifier = Modifier,
        @Once onMeasured: (widthPx: Float, density: Float, isRtl: Boolean) -> Unit = { _, _, _ -> },
    ) {
        var widthPx by signal(0f)
        var thumbWidthPx by signal(0f)
        var rtlSignal by signal(false)
        var scopeRef: ModifierScope? = null
        val interaction = Interaction()

        fun currentRtl(): Boolean = scopeRef?.isRtl ?: untrack { rtlSignal }

        val dragState = DraggableState { deltaPx ->
            val travel = widthPx - thumbWidthPx
            if (travel <= 0f) return@DraggableState
            val signed = if (currentRtl()) -deltaPx else deltaPx
            val next = (untrack { value } + signed / travel).coerceIn(0f, 1f)
            if (next != untrack { value }) onValueChange(next)
        }

        Box(
            modifier
                .interaction(interaction)
                .custom {
                    scopeRef = this
                    rtlSignal = isRtl
                    onPlaced { _, _, w, _ ->
                        widthPx = w.toFloat()
                        rtlSignal = isRtl
                        onMeasured(w.toFloat(), density, isRtl)
                    }
                }
                .draggable(
                    state = dragState,
                    orientation = Orientation.Horizontal,
                    interaction = interaction,
                    startDragImmediately = true,
                )
                .focusable(enabled = true, interaction = interaction)
                .onKeyEvent { e ->
                    if (e.action != KeyEvent.ACTION_DOWN) return@onKeyEvent false
                    val step = 0.1f
                    val cur = untrack { value }
                    val rtl = currentRtl()
                    val next =
                        when (e.keyCode) {
                            KeyCodes.DPAD_RIGHT -> if (rtl) cur - step else cur + step
                            KeyCodes.DPAD_LEFT -> if (rtl) cur + step else cur - step
                            else -> return@onKeyEvent false
                        }.coerceIn(0f, 1f)
                    onValueChange(next)
                    true
                }
                .rangeSemantics(
                    min = 0f,
                    max = 1f,
                    step = 0.1f,
                    onSetValue = { onValueChange(it.coerceIn(0f, 1f)) },
                ) {
                    value.coerceIn(0f, 1f)
                },
            contentAlignment = Alignment.CenterStart,
        ) {
            Box(Modifier.fillMaxWidth().height(4.dp))
            Box(
                Modifier.size(28.dp)
                    .onSizeChanged { w, _ -> thumbWidthPx = w.toFloat() }
                    .offset {
                        val travel = (widthPx - thumbWidthPx).coerceAtLeast(0f)
                        val x = value.coerceIn(0f, 1f) * travel
                        Offset(if (rtlSignal) -x else x, 0f)
                    }
            )
        }
    }

    @Test
    fun appBuiltCheckboxMatchesCheckboxBaseSemanticsAndBehavior() {
        var coreChecked by signal(false)
        var appChecked by signal(false)
        var appEnabled by signal(true)
        val coreInteraction = Interaction()
        val appInteraction = Interaction()
        var defaultIndDraws = 0
        var customIndDraws = 0

        val defaultInd =
            object : Indication {
                override fun draw(scope: DrawScope, state: InteractionState) {
                    if (state.isPressed) defaultIndDraws++
                }
            }
        val customInd =
            object : Indication {
                override fun draw(scope: DrawScope, state: InteractionState) {
                    if (state.isPressed) customIndDraws++
                }
            }
        val checkboxStyle = style {
            textStyle(TextStyle(fontSizeSp = 22f, fontWeight = FontWeight.Medium))
        }

        headless(widthDp = 300, heightDp = 240, density = 1f) {
                LocalIndication(defaultInd) {
                    Column(Modifier.fillMaxSize()) {
                        CheckboxBase(
                            checked = coreChecked,
                            onCheckedChange = { coreChecked = it },
                            modifier = Modifier.size(60.dp).contentDescription("CoreCheckbox"),
                            style = checkboxStyle,
                            interaction = coreInteraction,
                        ) {
                            Text("C")
                        }
                        AppCheckbox(
                            checked = appChecked,
                            onCheckedChange = { appChecked = it },
                            modifier = Modifier.size(60.dp).contentDescription("AppCheckbox"),
                            style = checkboxStyle,
                            enabled = appEnabled,
                            interaction = appInteraction,
                        ) {
                            Text("A")
                        }
                        AppCheckbox(
                            checked = false,
                            onCheckedChange = {},
                            modifier =
                                Modifier.size(60.dp)
                                    .indication(Interaction(), customInd)
                                    .contentDescription("CustomIndCheckbox"),
                        ) {}
                    }
                }
            }
            .use { app ->
                app.settle()

                val coreInfoBefore = findA11yByDesc(app, "CoreCheckbox")
                val appInfoBefore = findA11yByDesc(app, "AppCheckbox")
                assertEquals(coreInfoBefore.className, appInfoBefore.className)
                assertEquals(coreInfoBefore.isCheckable, appInfoBefore.isCheckable)
                @Suppress("DEPRECATION")
                assertEquals(coreInfoBefore.isChecked, appInfoBefore.isChecked)
                assertEquals(coreInfoBefore.isSelected, appInfoBefore.isSelected)
                assertEquals(coreInfoBefore.isClickable, appInfoBefore.isClickable)
                assertEquals(coreInfoBefore.isFocusable, appInfoBefore.isFocusable)
                assertTrue(appInfoBefore.isCheckable)
                @Suppress("DEPRECATION") assertFalse(appInfoBefore.isChecked)

                // Style.textStyle cascaded into child Text via LocalTextStyle (matching core's Text
                // bounds).
                val coreTextBounds = app.find("C")
                val appTextBounds = app.find("A")
                assertEquals(coreTextBounds.height, appTextBounds.height, 0.5f)
                assertTrue(
                    appTextBounds.height > 20f,
                    "22sp textStyle should produce >20dp tall glyph box, got ${appTextBounds.height}",
                )

                // Tap both: both toggle, update Interaction.SELECTED, and match TalkBack checked
                // state.
                app.tap("CoreCheckbox")
                app.tap("AppCheckbox")
                app.settle()
                assertTrue(coreChecked)
                assertTrue(appChecked)
                assertTrue(coreInteraction.has(Interaction.SELECTED))
                assertTrue(appInteraction.has(Interaction.SELECTED))

                val coreInfoAfter = findA11yByDesc(app, "CoreCheckbox")
                val appInfoAfter = findA11yByDesc(app, "AppCheckbox")
                @Suppress("DEPRECATION")
                assertEquals(coreInfoAfter.isChecked, appInfoAfter.isChecked)
                @Suppress("DEPRECATION") assertTrue(appInfoAfter.isChecked)

                // Default indication fired on press, while explicit .indication() suppressed
                // defaultIndication.
                appInteraction.set(Interaction.PRESSED, true)
                app.frame()
                assertTrue(
                    defaultIndDraws > 0,
                    "defaultIndication must draw when no explicit indication is set",
                )
                val drawsBeforeCustom = defaultIndDraws
                app.tap("CustomIndCheckbox")
                app.frame()
                assertEquals(
                    drawsBeforeCustom,
                    defaultIndDraws,
                    "defaultIndication must yield to explicit .indication()",
                )

                // Disabling prevents toggles.
                appEnabled = false
                app.settle()
                app.tap("AppCheckbox")
                app.settle()
                assertTrue(appChecked, "disabled AppCheckbox must ignore taps")
            }
    }

    @Test
    fun appBuiltTabMatchesToggleBaseTabSemanticsAndBehavior() {
        var coreSelected by signal(false)
        var appSelected by signal(false)
        val coreInteraction = Interaction()
        val appInteraction = Interaction()

        headless(widthDp = 300, heightDp = 200, density = 1f) {
                Column(Modifier.fillMaxSize()) {
                    ToggleBase(
                        checked = coreSelected,
                        onCheckedChange = { coreSelected = it },
                        modifier = Modifier.size(100.dp, 48.dp),
                        interaction = coreInteraction,
                        role = LNode.ROLE_TAB,
                    ) {
                        Text("CoreTab")
                    }
                    AppTab(
                        selected = appSelected,
                        onSelect = { appSelected = !appSelected },
                        modifier = Modifier.size(100.dp, 48.dp),
                        interaction = appInteraction,
                    ) {
                        Text("AppTab")
                    }
                }
            }
            .use { app ->
                app.settle()
                val coreBefore = findA11yByText(app, "CoreTab")
                val appBefore = findA11yByText(app, "AppTab")

                assertEquals(coreBefore.className, appBefore.className)
                assertEquals(coreBefore.isCheckable, appBefore.isCheckable)
                assertFalse(appBefore.isCheckable, "tabs report selected, never checkable")
                assertEquals(coreBefore.isSelected, appBefore.isSelected)
                assertFalse(appBefore.isSelected)
                assertEquals(coreBefore.isClickable, appBefore.isClickable)
                assertEquals(
                    coreBefore.extras.getCharSequence("AccessibilityNodeInfo.roleDescription"),
                    appBefore.extras.getCharSequence("AccessibilityNodeInfo.roleDescription"),
                )
                assertEquals(
                    "Tab",
                    appBefore.extras
                        .getCharSequence("AccessibilityNodeInfo.roleDescription")
                        ?.toString(),
                )

                app.tap("CoreTab")
                app.tap("AppTab")
                app.settle()
                assertTrue(coreSelected)
                assertTrue(appSelected)
                assertTrue(coreInteraction.has(Interaction.SELECTED))
                assertTrue(appInteraction.has(Interaction.SELECTED))

                val coreAfter = findA11yByText(app, "CoreTab")
                val appAfter = findA11yByText(app, "AppTab")
                assertEquals(coreAfter.isSelected, appAfter.isSelected)
                assertTrue(appAfter.isSelected)
                assertFalse(appAfter.isCheckable)
            }
    }

    @Test
    fun appBuiltTooltipTriggerMatchesCoreForLongPressHoverAndKeyboardFocus() {
        val coreAnchor = AnchorRef()
        val appAnchor = AnchorRef()
        val coreState = TooltipState(timeout = 1000.milliseconds, timeoutScaler = { d, _ -> d })
        val appState = TooltipState(timeout = 1000.milliseconds, timeoutScaler = { d, _ -> d })
        val appInteraction = Interaction()
        var appClicks = 0

        headless(widthDp = 400, heightDp = 600, density = 1f) {
                Column(Modifier.fillMaxSize().padding(top = 150.dp, start = 40.dp)) {
                    Box(
                        Modifier.size(120.dp, 48.dp)
                            .anchor(coreAnchor)
                            .clickable {}
                            .tooltipTrigger(coreState)
                    ) {
                        Text("CoreTrigger")
                    }
                    Box(
                        Modifier.size(120.dp, 48.dp).anchor(appAnchor).appTooltipTrigger(
                            appState,
                            appInteraction,
                        ) {
                            appClicks++
                        }
                    ) {
                        Text("AppTrigger")
                    }
                }
                TooltipBase(coreState, coreAnchor) { Text("CoreTip") }
                TooltipBase(appState, appAnchor) { Text("AppTip") }
            }
            .use { app ->
                app.settle()
                val coreInfo = findA11yByText(app, "CoreTrigger")
                val appInfo = findA11yByText(app, "AppTrigger")
                assertEquals(coreInfo.className, appInfo.className)
                assertEquals(coreInfo.isClickable, appInfo.isClickable)
                assertEquals(coreInfo.isLongClickable, appInfo.isLongClickable)
                assertEquals(coreInfo.isFocusable, appInfo.isFocusable)

                // Long press shows tooltip without firing onClick, then auto-dismisses.
                val target = app.find("AppTrigger")
                longPress(app, target.centerX, target.centerY)
                app.settle()
                assertTrue(appState.isVisible, "long press must show app-built tooltip")
                assertNotNull(app.findOrNull("AppTip"))
                assertEquals(0, appClicks, "long press must not fire onClick")

                app.frame(dtMillis = 1100L)
                app.settle()
                assertFalse(appState.isVisible, "long-press tooltip must auto-dismiss")
                assertNull(app.findOrNull("AppTip"))

                // Keyboard focus shows tooltip persistently and hides when focus moves away.
                assertTrue(app.host.focus.moveFocus(forward = true)) // CoreTrigger
                app.settle()
                assertTrue(coreState.isVisible)
                assertFalse(appState.isVisible)

                assertTrue(app.host.focus.moveFocus(forward = true)) // AppTrigger
                app.settle()
                assertFalse(coreState.isVisible)
                assertTrue(appState.isVisible, "keyboard focus must show app-built tooltip")
                assertNotNull(app.findOrNull("AppTip"))

                app.host.focus.clearFocus()
                app.settle()
                assertFalse(appState.isVisible, "clearing focus must hide app-built tooltip")

                // Pointer hover shows tooltip persistently and hides on exit.
                dispatchHover(app, MotionEvent.ACTION_HOVER_ENTER, target.centerX, target.centerY)
                app.settle()
                assertTrue(appState.isVisible, "hover enter must show app-built tooltip")
                dispatchHover(app, MotionEvent.ACTION_HOVER_EXIT, target.centerX, target.centerY)
                app.settle()
                assertFalse(appState.isVisible, "hover exit must hide app-built tooltip")
            }
    }

    @Test
    fun appBuiltNonClickableIconTooltipTriggerMatchesCoreAndLetsTapsReachParent() {
        val coreAnchor = AnchorRef()
        val appAnchor = AnchorRef()
        val coreState = TooltipState(timeout = 1000.milliseconds, timeoutScaler = { d, _ -> d })
        val appState = TooltipState(timeout = 1000.milliseconds, timeoutScaler = { d, _ -> d })
        var coreParentClicks = 0
        var appParentClicks = 0

        headless(widthDp = 400, heightDp = 600, density = 1f) {
                Column(Modifier.fillMaxSize().padding(top = 150.dp, start = 40.dp)) {
                    Box(Modifier.size(200.dp, 64.dp).clickable { coreParentClicks++ }) {
                        Box(
                            Modifier.size(48.dp)
                                .anchor(coreAnchor)
                                .tooltipTrigger(coreState)
                                .contentDescription("CoreInfoIcon")
                        ) {
                            Text("i")
                        }
                    }
                    Box(Modifier.size(200.dp, 64.dp).clickable { appParentClicks++ }) {
                        Box(
                            Modifier.size(48.dp)
                                .anchor(appAnchor)
                                .appAdditiveTooltipTrigger(appState)
                                .contentDescription("AppInfoIcon")
                        ) {
                            Text("i")
                        }
                    }
                }
                TooltipBase(coreState, coreAnchor) { Text("CoreIconTip") }
                TooltipBase(appState, appAnchor) { Text("AppIconTip") }
            }
            .use { app ->
                app.settle()

                // TalkBack semantics match core's tooltipTrigger on a non-clickable icon.
                val coreInfo = findA11yByDesc(app, "CoreInfoIcon")
                val appInfo = findA11yByDesc(app, "AppInfoIcon")
                assertEquals(coreInfo.className, appInfo.className)
                assertEquals(coreInfo.isClickable, appInfo.isClickable)
                assertFalse(
                    appInfo.isClickable,
                    "plain icon tooltip trigger must not become clickable",
                )
                assertEquals(coreInfo.isLongClickable, appInfo.isLongClickable)
                assertTrue(appInfo.isLongClickable)
                assertEquals(coreInfo.isFocusable, appInfo.isFocusable)
                assertTrue(appInfo.isFocusable)

                // Tapping either icon still reaches its clickable parent card.
                app.tap(64f, 174f) // CoreInfoIcon
                app.tap(64f, 238f) // AppInfoIcon
                app.settle()
                assertEquals(
                    1,
                    coreParentClicks,
                    "tap on core non-clickable icon must reach parent",
                )
                assertEquals(1, appParentClicks, "tap on app non-clickable icon must reach parent")
                assertFalse(coreState.isVisible)
                assertFalse(appState.isVisible)

                // Long pressing the app-built icon shows its tooltip without clicking the parent,
                // then auto-dismisses.
                longPress(app, 64f, 238f)
                app.settle()
                assertTrue(
                    appState.isVisible,
                    "long press on app-built plain icon must show tooltip",
                )
                assertNotNull(app.findOrNull("AppIconTip"))
                assertEquals(1, appParentClicks, "long press must not click the parent")

                app.frame(dtMillis = 1100L)
                app.settle()
                assertFalse(appState.isVisible, "long-press tooltip must auto-dismiss")
                assertNull(app.findOrNull("AppIconTip"))

                // Keyboard focus traverses parent -> core icon -> parent -> app icon, showing
                // tooltips persistently.
                assertTrue(app.host.focus.moveFocus(forward = true)) // core parent
                assertTrue(app.host.focus.moveFocus(forward = true)) // CoreInfoIcon
                app.settle()
                assertTrue(coreState.isVisible)
                assertFalse(appState.isVisible)

                assertTrue(app.host.focus.moveFocus(forward = true)) // app parent
                app.settle()
                assertFalse(coreState.isVisible)
                assertFalse(appState.isVisible)

                assertTrue(app.host.focus.moveFocus(forward = true)) // AppInfoIcon
                app.settle()
                assertTrue(appState.isVisible, "keyboard focus must show app-built icon tooltip")
                assertNotNull(app.findOrNull("AppIconTip"))

                app.host.focus.clearFocus()
                app.settle()
                assertFalse(appState.isVisible)

                // Hover enter/exit on the plain icon shows and hides the tooltip.
                dispatchHover(app, MotionEvent.ACTION_HOVER_ENTER, 64f, 238f)
                app.settle()
                assertTrue(
                    appState.isVisible,
                    "hover enter on app-built plain icon must show tooltip",
                )
                dispatchHover(app, MotionEvent.ACTION_HOVER_EXIT, 64f, 238f)
                app.settle()
                assertFalse(
                    appState.isVisible,
                    "hover exit on app-built plain icon must hide tooltip",
                )
            }
    }

    @Test
    fun appBuiltSliderTrackReadsWidthAndRtlViaModifierCustomAndMatchesSliderBase() {
        var coreValue by signal(0.5f)
        var appValue by signal(0.5f)
        var observedWidth = 0f
        var observedDensity = 0f
        var observedRtl: Boolean? = null

        headless(widthDp = 300, heightDp = 200, density = 2f) {
                WithLayoutDirection(LayoutDirection.Rtl) {
                    Column(Modifier.fillMaxSize()) {
                        SliderBase(
                            value = coreValue,
                            onValueChange = { coreValue = it },
                            modifier =
                                Modifier.width(228.dp)
                                    .height(40.dp)
                                    .contentDescription("CoreSlider"),
                            track = { Box(Modifier.fillMaxWidth().height(4.dp)) },
                            thumb = { Box(Modifier.size(28.dp)) },
                        )
                        AppSliderTrack(
                            value = appValue,
                            onValueChange = { appValue = it },
                            modifier =
                                Modifier.width(228.dp)
                                    .height(40.dp)
                                    .contentDescription("AppSlider"),
                            onMeasured = { w, d, rtl ->
                                observedWidth = w
                                observedDensity = d
                                observedRtl = rtl
                            },
                        )
                    }
                }
            }
            .use { app ->
                app.settle()
                assertEquals(
                    456f,
                    observedWidth,
                    0.5f,
                    "Modifier.custom onPlaced must report placed px width",
                )
                assertEquals(
                    2f,
                    observedDensity,
                    0.01f,
                    "ModifierScope.density must match display density",
                )
                assertEquals(
                    true,
                    observedRtl,
                    "ModifierScope.isRtl must report effective RTL direction",
                )

                val coreInfo = findA11yByDesc(app, "CoreSlider")
                val appInfo = findA11yByDesc(app, "AppSlider")
                assertEquals(coreInfo.className, appInfo.className)
                assertEquals(coreInfo.isFocusable, appInfo.isFocusable)
                assertEquals(coreInfo.rangeInfo?.current, appInfo.rangeInfo?.current)
                assertEquals(coreInfo.rangeInfo?.min, appInfo.rangeInfo?.min)
                assertEquals(coreInfo.rangeInfo?.max, appInfo.rangeInfo?.max)

                // In RTL, dragging physically left increases both sliders by the same delta.
                app.drag(fromXDp = 150f, fromYDp = 20f, toXDp = 100f, toYDp = 20f)
                app.drag(fromXDp = 150f, fromYDp = 60f, toXDp = 100f, toYDp = 60f)
                app.settle()
                assertTrue(
                    coreValue > 0.5f,
                    "core RTL drag left must increase value (was $coreValue)",
                )
                assertTrue(appValue > 0.5f, "app RTL drag left must increase value (was $appValue)")

                // Focus app slider and press DPAD_LEFT -> increases in RTL.
                assertTrue(app.host.focus.moveFocus(forward = true)) // CoreSlider
                assertTrue(app.host.focus.moveFocus(forward = true)) // AppSlider
                val beforeKey = appValue
                app.key(KeyEvent.KEYCODE_DPAD_LEFT)
                app.settle()
                assertTrue(appValue > beforeKey, "DPAD_LEFT in RTL must increase app slider value")
            }
    }

    private fun longPress(app: HeadlessApp, xDp: Float, yDp: Float) {
        val x = xDp * app.density
        val y = yDp * app.density
        val downTime = SystemClock.uptimeMillis()
        val down = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, x, y, 0)
        try {
            app.host.dispatchTouchEvent(down)
        } finally {
            down.recycle()
        }
        app.frame(dtMillis = ViewConfiguration.getLongPressTimeout().toLong() + 50L)
        val upTime = SystemClock.uptimeMillis()
        val up = MotionEvent.obtain(downTime, upTime, MotionEvent.ACTION_UP, x, y, 0)
        try {
            app.host.dispatchTouchEvent(up)
        } finally {
            up.recycle()
        }
        app.frame(dtMillis = 0L)
    }

    private fun dispatchHover(app: HeadlessApp, action: Int, xDp: Float, yDp: Float) {
        val now = SystemClock.uptimeMillis()
        val event = MotionEvent.obtain(now, now, action, xDp * app.density, yDp * app.density, 0)
        try {
            app.host.dispatchGenericMotionEvent(event)
        } finally {
            event.recycle()
        }
    }
}
