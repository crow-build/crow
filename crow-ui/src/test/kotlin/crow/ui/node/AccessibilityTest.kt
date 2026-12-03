package crow.ui.node

import android.content.Context
import android.graphics.Rect
import android.os.Bundle
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeProvider
import android.widget.FrameLayout
import androidx.test.core.app.ApplicationProvider
import crow.runtime.For
import crow.runtime.InputTransformation
import crow.runtime.LazyItems
import crow.runtime.PasswordTransformation
import crow.runtime.TextRange
import crow.runtime.TextState
import crow.signals.Reactivity
import crow.signals.Scheduler
import crow.signals.flush
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.style.Interaction
import crow.style.Style
import crow.ui.Box
import crow.ui.ButtonBase
import crow.ui.CircularProgress
import crow.ui.Column
import crow.ui.KeyboardOptions
import crow.ui.KeyboardType
import crow.ui.LazyColumn
import crow.ui.LazyRow
import crow.ui.LazyVerticalGrid
import crow.ui.LiveRegion
import crow.ui.Modifier
import crow.ui.Row
import crow.ui.Text
import crow.ui.TextField
import crow.ui.clearAndSetSemantics
import crow.ui.clickable
import crow.ui.contentDescription
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.height
import crow.ui.semantics
import crow.ui.setContent
import crow.ui.size
import crow.ui.width
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.shadows.ShadowLooper

@RunWith(RobolectricTestRunner::class)
class AccessibilityTest {
    private lateinit var context: Context
    private lateinit var parent: RecordingParent
    private lateinit var host: CrowView
    private val style = TextNodeStyle(sizePx = 16f, color = 0xFF000000.toInt())

    private class RecordingParent(context: Context) : FrameLayout(context) {
        val events = ArrayList<AccessibilityEvent>()

        override fun requestSendAccessibilityEvent(
            child: View,
            event: AccessibilityEvent,
        ): Boolean {
            events += event
            return true
        }
    }

    @Before
    fun setUp() {
        Reactivity.scheduler = Scheduler.Manual
        context = ApplicationProvider.getApplicationContext()
        val am = context.getSystemService(Context.ACCESSIBILITY_SERVICE) as AccessibilityManager
        val shadowAm = Shadows.shadowOf(am)
        shadowAm.setEnabled(true)
        shadowAm.setTouchExplorationEnabled(true)
        val activity =
            Robolectric.buildActivity(android.app.Activity::class.java)
                .create()
                .start()
                .resume()
                .visible()
                .get()
        parent = RecordingParent(activity)
        host = CrowView(activity)
        parent.addView(host, ViewGroup.LayoutParams(400, 600))
        activity.setContentView(parent)
    }

    private fun mount(root: LNode, width: Int = 400, height: Int = 600): AccessibilityNodeProvider {
        host.root = root
        layout(width, height)
        return host.accessibilityNodeProvider
    }

    private fun layout(width: Int = 400, height: Int = 600) {
        val ws = View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY)
        val hs = View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY)
        host.measure(ws, hs)
        host.layout(0, 0, width, height)
    }

    private fun infoFor(provider: AccessibilityNodeProvider, node: LNode): AccessibilityNodeInfo? {
        // Trigger a snapshot refresh through the host root first.
        provider.createAccessibilityNodeInfo(AccessibilityNodeProvider.HOST_VIEW_ID)
        val id = node.accessibilityId()
        if (id == 0) return null
        return provider.createAccessibilityNodeInfo(id)
    }

    @Test
    fun semanticMergingCombinesNonInteractiveTextIntoClickableAncestor() {
        val root =
            LNode(LNode.COLUMN).apply {
                width = LNode.FILL
                height = LNode.FILL
            }

        // Clickable card with decorative image + two text children -> merged into one virtual view.
        val card =
            LNode(LNode.ROW).apply {
                width = LNode.FILL
                clickable {}
            }
        val decorativeImage =
            ImageNode().apply {
                width = 40
                height = 40
                contentDescription = null
            }
        val textCol = LNode(LNode.COLUMN)
        val title = TextNode("Show details", style)
        val subtitle = TextNode("900 x 200 px", style)
        textCol.append(title)
        textCol.append(subtitle)
        card.append(decorativeImage)
        card.append(textCol)
        root.append(card)

        // Icon-only clickable button merges child image contentDescription.
        val iconBtn =
            LNode(LNode.BOX).apply {
                width = 48
                height = 48
                clickable {}
            }
        val icon =
            ImageNode().apply {
                width = 24
                height = 24
                contentDescription = "Settings"
            }
        iconBtn.append(icon)
        root.append(iconBtn)

        // Standalone described image is exposed as ImageView; decorative image is not.
        val standaloneImage =
            ImageNode().apply {
                width = 48
                height = 48
                contentDescription = "Pikachu"
            }
        val standaloneDecorative =
            ImageNode().apply {
                width = 48
                height = 48
                contentDescription = null
            }
        root.append(standaloneImage)
        root.append(standaloneDecorative)

        // Nested clickable inside clickable stays separate and keeps its own text.
        val outer = LNode(LNode.COLUMN).apply { clickable {} }
        val outerLabel = TextNode("Outer", style)
        val inner = LNode(LNode.BOX).apply { clickable {} }
        val innerLabel = TextNode("Inner", style)
        inner.append(innerLabel)
        outer.append(outerLabel)
        outer.append(inner)
        root.append(outer)

        val provider = mount(root)
        val hostInfo =
            provider.createAccessibilityNodeInfo(AccessibilityNodeProvider.HOST_VIEW_ID)!!
        assertEquals("android.view.ViewGroup", hostInfo.className)
        assertFalse(hostInfo.isFocusable)
        // Exposed top-level virtual views: card, iconBtn, standaloneImage, outer (4 total).
        assertEquals(4, hostInfo.childCount)

        val cardInfo = infoFor(provider, card)!!
        assertTrue(cardInfo.isImportantForAccessibility)
        assertEquals("android.widget.Button", cardInfo.className)
        assertEquals("Show details, 900 x 200 px", cardInfo.text)
        assertEquals(0, cardInfo.childCount)
        assertNull(infoFor(provider, title))
        assertNull(infoFor(provider, subtitle))
        assertNull(infoFor(provider, decorativeImage))

        val iconBtnInfo = infoFor(provider, iconBtn)!!
        assertEquals("Settings", iconBtnInfo.contentDescription)
        assertNull(iconBtnInfo.text)
        assertEquals(0, iconBtnInfo.childCount)
        assertNull(infoFor(provider, icon))

        val imageInfo = infoFor(provider, standaloneImage)!!
        assertEquals("android.widget.ImageView", imageInfo.className)
        assertEquals("Pikachu", imageInfo.contentDescription)
        assertNull(infoFor(provider, standaloneDecorative))

        val outerInfo = infoFor(provider, outer)!!
        assertEquals("Outer", outerInfo.text)
        assertEquals(1, outerInfo.childCount)
        val innerInfo = infoFor(provider, inner)!!
        assertEquals("Inner", innerInfo.text)
        assertEquals(0, innerInfo.childCount)
    }

    @Test
    fun rolesCheckedSelectedRangeInfoAndDisabledState() {
        val root =
            LNode(LNode.COLUMN).apply {
                width = LNode.FILL
                height = LNode.FILL
            }

        var clicks = 0
        val interaction = Interaction()
        val button =
            LNode(LNode.BOX).apply {
                width = 100
                height = 48
                setInteraction(interaction)
                clickable(LNode.ROLE_BUTTON) { clicks++ }
            }
        button.append(TextNode("Save", style))

        val checkbox =
            LNode(LNode.BOX).apply {
                width = 48
                height = 48
                clickable(LNode.ROLE_CHECKBOX) {}
                checked = LNode.CHECKED
            }
        val switchNode =
            LNode(LNode.BOX).apply {
                width = 48
                height = 48
                clickable(LNode.ROLE_SWITCH) {}
                checked = LNode.UNCHECKED
            }
        val radioGroup = LNode(LNode.COLUMN).apply { role = LNode.ROLE_RADIO_GROUP }
        val radio =
            LNode(LNode.BOX).apply {
                width = 48
                height = 48
                clickable(LNode.ROLE_RADIO) {}
                checked = LNode.CHECKED
            }
        radioGroup.append(radio)

        val tab =
            LNode(LNode.BOX).apply {
                width = 80
                height = 48
                clickable(LNode.ROLE_TAB) {}
                selected = true
            }
        tab.append(TextNode("Home", style))

        val progress =
            LNode(LNode.BOX).apply {
                width = 200
                height = 8
                role = LNode.ROLE_PROGRESS
                rangeInfo = floatArrayOf(0.4f, 0f, 1f)
            }

        root.append(button)
        root.append(checkbox)
        root.append(switchNode)
        root.append(radioGroup)
        root.append(tab)
        root.append(progress)

        val provider = mount(root)

        val cbInfo = infoFor(provider, checkbox)!!
        assertEquals("android.widget.CheckBox", cbInfo.className)
        assertTrue(cbInfo.isCheckable)
        @Suppress("DEPRECATION") assertTrue(cbInfo.isChecked)

        val swInfo = infoFor(provider, switchNode)!!
        assertEquals("android.widget.Switch", swInfo.className)
        assertTrue(swInfo.isCheckable)
        @Suppress("DEPRECATION") assertFalse(swInfo.isChecked)

        val rgInfo = infoFor(provider, radioGroup)!!
        assertEquals("android.widget.RadioGroup", rgInfo.className)
        assertEquals(1, rgInfo.childCount)
        val radioInfo = infoFor(provider, radio)!!
        assertEquals("android.widget.RadioButton", radioInfo.className)
        assertTrue(radioInfo.isCheckable)

        val tabInfo = infoFor(provider, tab)!!
        assertEquals("Tab", tabInfo.extras.getCharSequence("AccessibilityNodeInfo.roleDescription"))
        assertTrue(tabInfo.isSelected)
        assertFalse(tabInfo.isCheckable)
        assertEquals("Home", tabInfo.text)

        val progressInfo = infoFor(provider, progress)!!
        assertEquals("android.widget.ProgressBar", progressInfo.className)
        assertNotNull(progressInfo.rangeInfo)
        assertEquals(
            AccessibilityNodeInfo.RangeInfo.RANGE_TYPE_PERCENT,
            progressInfo.rangeInfo.type,
        )
        assertEquals(0.4f, progressInfo.rangeInfo.current)
        assertEquals(0f, progressInfo.rangeInfo.min)
        assertEquals(1f, progressInfo.rangeInfo.max)

        // Enabled button clicks; disabled button rejects ACTION_CLICK.
        val enabledBtn = infoFor(provider, button)!!
        assertTrue(enabledBtn.isEnabled)
        assertTrue(
            enabledBtn.actionList.contains(AccessibilityNodeInfo.AccessibilityAction.ACTION_CLICK)
        )
        assertTrue(
            provider.performAction(
                button.accessibilityId(),
                AccessibilityNodeInfo.ACTION_CLICK,
                null,
            )
        )
        assertEquals(1, clicks)

        interaction.set(Interaction.DISABLED, true)
        val disabledBtn = infoFor(provider, button)!!
        assertFalse(disabledBtn.isEnabled)
        assertFalse(
            disabledBtn.actionList.contains(AccessibilityNodeInfo.AccessibilityAction.ACTION_CLICK)
        )
        assertFalse(
            provider.performAction(
                button.accessibilityId(),
                AccessibilityNodeInfo.ACTION_CLICK,
                null,
            )
        )
        assertEquals(1, clicks)
    }

    @Test
    fun hiddenDormantAndInertSubtreesAreNotExposed() {
        val root =
            LNode(LNode.BOX).apply {
                width = LNode.FILL
                height = LNode.FILL
            }

        // Background screen behind a modal dialog: marked inert.
        val screenBelow =
            LNode(LNode.COLUMN).apply {
                width = LNode.FILL
                height = LNode.FILL
            }
        val belowButton =
            LNode(LNode.BOX).apply {
                width = 100
                height = 48
                clickable {}
            }
        belowButton.append(TextNode("Behind dialog", style))
        screenBelow.append(belowButton)

        // Hidden Loading region and dormant covered screen.
        val hiddenNode = TextNode("Hidden loading", style).apply { isHidden = true }
        val dormantNode = TextNode("Dormant screen", style).apply { isDormant = true }

        // Modal dialog on top.
        val dialog =
            LNode(LNode.COLUMN).apply {
                width = 200
                height = 100
            }
        val dialogBtn =
            LNode(LNode.BOX).apply {
                width = 100
                height = 48
                clickable {}
            }
        dialogBtn.append(TextNode("Confirm", style))
        dialog.append(dialogBtn)

        root.append(screenBelow)
        root.append(hiddenNode)
        root.append(dormantNode)
        root.append(dialog)

        val provider = mount(root)
        // Before modal inertness: belowButton is reachable; hidden and dormant are not.
        assertNotNull(infoFor(provider, belowButton))
        assertNull(infoFor(provider, hiddenNode))
        assertNull(infoFor(provider, dormantNode))
        assertNotNull(infoFor(provider, dialogBtn))

        // Focus belowButton with accessibility focus, then mark screenBelow inert (dialog opens).
        assertTrue(
            provider.performAction(
                belowButton.accessibilityId(),
                AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS,
                null,
            )
        )
        assertNotNull(provider.findFocus(AccessibilityNodeInfo.FOCUS_ACCESSIBILITY))

        screenBelow.isInert = true
        assertNull(infoFor(provider, belowButton))
        assertTrue(
            provider
                .findAccessibilityNodeInfosByText("Behind", AccessibilityNodeProvider.HOST_VIEW_ID)
                .orEmpty()
                .isEmpty()
        )
        assertEquals(
            1,
            provider
                .findAccessibilityNodeInfosByText("Confirm", AccessibilityNodeProvider.HOST_VIEW_ID)
                .orEmpty()
                .size,
        )

        // Pending content-change event clears stale accessibility focus on the now-inert node.
        ShadowLooper.runUiThreadTasksIncludingDelayedTasks()
        assertNull(provider.findFocus(AccessibilityNodeInfo.FOCUS_ACCESSIBILITY))
    }

    @Test
    fun actionsFocusLongClickAndStableIdsAcrossUpdates() {
        val root =
            LNode(LNode.COLUMN).apply {
                width = LNode.FILL
                height = LNode.FILL
            }
        var longClicks = 0
        val label = TextNode("Count: 0", style)
        val btn =
            LNode(LNode.BOX).apply {
                width = 120
                height = 48
                clickable {}
                onLongClick = { longClicks++ }
            }
        btn.append(label)
        root.append(btn)

        val provider = mount(root)
        val initialId = btn.ensureAccessibilityId()
        assertEquals("Count: 0", infoFor(provider, btn)!!.text)

        // Update text and re-layout: ID stays identical.
        label.setText("Count: 1")
        layout()
        assertEquals(initialId, btn.accessibilityId())
        assertEquals("Count: 1", provider.createAccessibilityNodeInfo(initialId)!!.text)

        // Long click.
        parent.events.clear()
        assertTrue(provider.performAction(initialId, AccessibilityNodeInfo.ACTION_LONG_CLICK, null))
        assertEquals(1, longClicks)
        assertTrue(parent.events.any { it.eventType == AccessibilityEvent.TYPE_VIEW_LONG_CLICKED })

        // Input focus and findFocus(FOCUS_INPUT).
        parent.events.clear()
        assertTrue(provider.performAction(initialId, AccessibilityNodeInfo.ACTION_FOCUS, null))
        assertTrue(host.focus.focused === btn)
        assertTrue(provider.createAccessibilityNodeInfo(initialId)!!.isFocused)
        assertEquals("Count: 1", provider.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)!!.text)
        assertTrue(parent.events.any { it.eventType == AccessibilityEvent.TYPE_VIEW_FOCUSED })

        assertTrue(
            provider.performAction(initialId, AccessibilityNodeInfo.ACTION_CLEAR_FOCUS, null)
        )
        assertNull(host.focus.focused)
        assertNull(provider.findFocus(AccessibilityNodeInfo.FOCUS_INPUT))
    }

    @Test
    fun scrollActionsWorkOnVerticalScrollAndLazyColumn() {
        // VerticalScroll with 20 items of 50px each inside a 200px viewport.
        val scroll =
            LNode(LNode.SCROLL).apply {
                width = LNode.FILL
                height = 200
            }
        val items =
            List(20) { i ->
                TextNode("Row $i", style).apply {
                    width = LNode.FILL
                    height = 50
                }
            }
        items.forEach { scroll.append(it) }

        val provider = mount(scroll, width = 400, height = 200)
        val scrollInfo0 = infoFor(provider, scroll)!!
        assertEquals("android.widget.ScrollView", scrollInfo0.className)
        assertTrue(scrollInfo0.isScrollable)
        assertTrue(
            scrollInfo0.actionList.contains(
                AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD
            )
        )
        assertFalse(
            scrollInfo0.actionList.contains(
                AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD
            )
        )

        // Row 0 is visible; Row 15 is off-screen.
        assertTrue(infoFor(provider, items[0])!!.isVisibleToUser)
        assertFalse(infoFor(provider, items[15])!!.isVisibleToUser)

        // Scroll forward moves scrollY and emits TYPE_VIEW_SCROLLED.
        parent.events.clear()
        assertTrue(
            provider.performAction(
                scroll.accessibilityId(),
                AccessibilityNodeInfo.ACTION_SCROLL_FORWARD,
                null,
            )
        )
        assertTrue(scroll.scrollY > 0)
        ShadowLooper.runUiThreadTasksIncludingDelayedTasks()
        assertTrue(parent.events.any { it.eventType == AccessibilityEvent.TYPE_VIEW_SCROLLED })

        val scrollInfo1 = infoFor(provider, scroll)!!
        assertTrue(
            scrollInfo1.actionList.contains(
                AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD
            )
        )
        assertTrue(
            provider.performAction(
                scroll.accessibilityId(),
                AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD,
                null,
            )
        )
        assertEquals(0, scroll.scrollY)

        // LazyListNode with 100 items of 50px each inside a 200px viewport.
        val lazy =
            LazyListNode(horizontal = false).apply {
                width = LNode.FILL
                height = 200
            }
        lazy.items =
            object : LazyItems {
                override val count: Int = 100

                override fun key(index: Int): Any = index

                override fun indexOf(key: Any?): Int = (key as? Int) ?: -1

                override fun measure(index: Int, crossSize: Int): Int {
                    val child =
                        lazy.nodes.getOrPut(index) {
                            TextNode("Lazy $index", style).apply {
                                width = LNode.FILL
                                height = 50
                                lazy.append(this)
                            }
                        }
                    return lazy.measureItem(child, crossSize)
                }

                override fun isMounted(index: Int): Boolean = lazy.nodes.containsKey(index)

                override fun setVisible(key: Any?, visible: Boolean) {}

                override fun retainOnly(keep: Set<Any?>) {
                    val it = lazy.nodes.entries.iterator()
                    while (it.hasNext()) {
                        val (k, n) = it.next()
                        if (k !in keep) {
                            lazy.remove(n)
                            it.remove()
                        }
                    }
                }
            }

        val lazyProvider = mount(lazy, width = 400, height = 200)
        val lazyInfo0 = infoFor(lazyProvider, lazy)!!
        assertEquals("android.widget.ListView", lazyInfo0.className)
        assertTrue(lazyInfo0.isScrollable)
        assertEquals(100, lazyInfo0.collectionInfo.rowCount)
        assertEquals(0, lazy.layout.firstVisibleIndex)

        assertTrue(
            lazyProvider.performAction(
                lazy.accessibilityId(),
                AccessibilityNodeInfo.ACTION_SCROLL_FORWARD,
                null,
            )
        )
        layout(width = 400, height = 200)
        assertTrue(lazy.layout.firstVisibleIndex > 0)
        // New items were mounted and exposed in accessibility.
        val newFirst = lazy.layout.placed.first().index
        assertNotNull(infoFor(lazyProvider, lazy.nodes[newFirst]!!))
    }

    @Test
    fun textFieldSupportsSetTextSetSelectionAndHidesInternalTextNode() {
        val state =
            TextState("hi").apply {
                maxLength = 10
                inputTransformation = InputTransformation { edit, before ->
                    if (edit.any { it == '!' })
                        edit.revertAllChanges(before, TextRange(before.length))
                }
            }
        val field =
            TextFieldNode(style).apply {
                width = 300
                height = 48
                this.state = state
                textNode.setText(state.text)
            }
        val provider = mount(field)

        val fieldInfo = infoFor(provider, field)!!
        assertEquals("android.widget.EditText", fieldInfo.className)
        assertTrue(fieldInfo.isEditable)
        assertTrue(fieldInfo.isFocusable)
        assertEquals("hi", fieldInfo.text)
        assertEquals(10, fieldInfo.maxTextLength)
        assertEquals(0, fieldInfo.childCount)
        assertNull(infoFor(provider, field.textNode))

        // ACTION_SET_TEXT updates TextState and emits TYPE_VIEW_TEXT_CHANGED.
        parent.events.clear()
        val setTextArgs =
            Bundle().apply {
                putCharSequence(
                    AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                    "hello",
                )
            }
        assertTrue(
            provider.performAction(
                field.accessibilityId(),
                AccessibilityNodeInfo.ACTION_SET_TEXT,
                setTextArgs,
            )
        )
        assertEquals("hello", state.text)
        assertEquals("hello", infoFor(provider, field)!!.text)
        assertTrue(parent.events.any { it.eventType == AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED })

        // InputTransformation still enforced on ACTION_SET_TEXT.
        val badArgs =
            Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "no!")
            }
        assertTrue(
            provider.performAction(
                field.accessibilityId(),
                AccessibilityNodeInfo.ACTION_SET_TEXT,
                badArgs,
            )
        )
        assertEquals("hello", state.text)

        // ACTION_SET_SELECTION updates selection and emits TYPE_VIEW_TEXT_SELECTION_CHANGED.
        parent.events.clear()
        val selArgs =
            Bundle().apply {
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, 1)
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, 4)
            }
        assertTrue(
            provider.performAction(
                field.accessibilityId(),
                AccessibilityNodeInfo.ACTION_SET_SELECTION,
                selArgs,
            )
        )
        assertEquals(TextRange(1, 4), state.selection)
        val updatedInfo = infoFor(provider, field)!!
        assertEquals(1, updatedInfo.textSelectionStart)
        assertEquals(4, updatedInfo.textSelectionEnd)
        assertTrue(
            updatedInfo.actionList.contains(AccessibilityNodeInfo.AccessibilityAction.ACTION_COPY)
        )
        assertTrue(
            updatedInfo.actionList.contains(AccessibilityNodeInfo.AccessibilityAction.ACTION_CUT)
        )
        assertTrue(
            parent.events.any {
                it.eventType == AccessibilityEvent.TYPE_VIEW_TEXT_SELECTION_CHANGED
            }
        )
    }

    @Test
    fun hoverEventsDispatchExploreByTouchAndRespectBounds() {
        val root =
            LNode(LNode.COLUMN).apply {
                width = LNode.FILL
                height = LNode.FILL
            }
        val first =
            LNode(LNode.BOX).apply {
                width = 200
                height = 60
                clickable {}
            }
        first.append(TextNode("First", style))
        val second =
            LNode(LNode.BOX).apply {
                width = 200
                height = 60
                clickable {}
            }
        second.append(TextNode("Second", style))
        root.append(first)
        root.append(second)

        val provider = mount(root)
        val hostLoc = IntArray(2)
        host.getLocationOnScreen(hostLoc)
        val firstBounds = Rect()
        infoFor(provider, first)!!.getBoundsInScreen(firstBounds)
        assertEquals(Rect(hostLoc[0], hostLoc[1], hostLoc[0] + 200, hostLoc[1] + 60), firstBounds)

        parent.events.clear()
        val now = SystemClock.uptimeMillis()
        val enterFirst = MotionEvent.obtain(now, now, MotionEvent.ACTION_HOVER_ENTER, 50f, 30f, 0)
        assertTrue(host.dispatchGenericMotionEvent(enterFirst))
        enterFirst.recycle()
        assertTrue(parent.events.any { it.eventType == AccessibilityEvent.TYPE_VIEW_HOVER_ENTER })

        parent.events.clear()
        val moveSecond =
            MotionEvent.obtain(now, now + 10, MotionEvent.ACTION_HOVER_MOVE, 50f, 90f, 0)
        assertTrue(host.dispatchGenericMotionEvent(moveSecond))
        moveSecond.recycle()
        assertTrue(parent.events.any { it.eventType == AccessibilityEvent.TYPE_VIEW_HOVER_ENTER })
        assertTrue(parent.events.any { it.eventType == AccessibilityEvent.TYPE_VIEW_HOVER_EXIT })

        parent.events.clear()
        val exit = MotionEvent.obtain(now, now + 20, MotionEvent.ACTION_HOVER_EXIT, 50f, 90f, 0)
        assertTrue(host.dispatchGenericMotionEvent(exit))
        exit.recycle()
        assertTrue(parent.events.any { it.eventType == AccessibilityEvent.TYPE_VIEW_HOVER_EXIT })
    }

    private fun LNode.collect(predicate: (LNode) -> Boolean): List<LNode> {
        val out = ArrayList<LNode>()
        fun walk(n: LNode) {
            if (predicate(n)) out += n
            n.children?.forEach { walk(it) }
        }
        walk(this)
        return out
    }

    @Test
    fun semanticsClearAndSetSemanticsAndContentDescriptionModifiers() {
        var wifiOn by signal(false)
        var statusText by signal("Idle")
        var longClicks = 0

        val owner = host.setContent {
            Column(Modifier.fillMaxSize()) {
                // Heading + Polite liveRegion.
                Text(
                    "Network Settings",
                    modifier =
                        Modifier.semantics {
                            heading()
                        },
                )
                Text(
                    statusText,
                    modifier =
                        Modifier.semantics {
                            liveRegion = LiveRegion.Polite
                        },
                )

                // Live lambda contentDescription & stateDescription + onLongClick(label) + role.
                Box(
                    Modifier.size(120.dp, 48.dp)
                        .clickable { wifiOn = !wifiOn }
                        .semantics {
                            contentDescription { if (wifiOn) "Turn off Wi-Fi" else "Turn on Wi-Fi" }
                            stateDescription { if (wifiOn) "Connected" else "Disconnected" }
                            onLongClick("Open Wi-Fi settings") { longClicks++ }
                            role = LNode.ROLE_SWITCH
                        }
                )

                // Shorthand Modifier.contentDescription (reactive @Props expression).
                Box(
                    Modifier.size(48.dp)
                        .contentDescription(if (wifiOn) "Signal full" else "No signal")
                )

                // clearAndSetSemantics stops children from merging into it and replaces
                // description.
                Box(
                    Modifier.size(100.dp, 48.dp)
                        .clickable {}
                        .clearAndSetSemantics {
                            contentDescription = "Rating: 4 of 5 stars"
                        }
                ) {
                    Text("★★★★☆")
                }

                // Empty clearAndSetSemantics hides a decorative subtree completely.
                Box(Modifier.clearAndSetSemantics {}) {
                    Text("Decorative glyph")
                }

                // semantics(mergeDescendants = true) merges non-interactive children on a
                // non-clickable container.
                Row(Modifier.semantics(mergeDescendants = true) {}) {
                    Text("Battery")
                    Text("85%")
                }
            }
        }
        try {
            flush()
            layout()
            val provider = host.accessibilityNodeProvider
            val root = host.root!!

            // 1. Heading
            val headingNode =
                root.collect { it is TextNode && it.text.toString() == "Network Settings" }.single()
            val headingInfo = infoFor(provider, headingNode)!!
            assertTrue(headingInfo.isHeading)
            assertEquals("Network Settings", headingInfo.text)

            // 2. LiveRegion
            val liveNode = root.collect { it is TextNode && it.text.toString() == "Idle" }.single()
            val liveInfo = infoFor(provider, liveNode)!!
            assertEquals(View.ACCESSIBILITY_LIVE_REGION_POLITE, liveInfo.liveRegion)

            // 3. Live contentDescription, stateDescription, role, and custom onLongClick label
            val wifiNode = root.collect { it.role == LNode.ROLE_SWITCH }.single()
            val wifiInfo0 = infoFor(provider, wifiNode)!!
            assertEquals("android.widget.Switch", wifiInfo0.className)
            assertEquals("Turn on Wi-Fi", wifiInfo0.contentDescription)
            assertEquals("Disconnected", wifiInfo0.stateDescription)
            val longClickAction =
                wifiInfo0.actionList.firstOrNull {
                    it.id == AccessibilityNodeInfo.ACTION_LONG_CLICK
                }
            assertNotNull(longClickAction)
            assertEquals("Open Wi-Fi settings", longClickAction.label)

            assertTrue(
                provider.performAction(
                    wifiNode.accessibilityId(),
                    AccessibilityNodeInfo.ACTION_LONG_CLICK,
                    null,
                )
            )
            assertEquals(1, longClicks)

            // Flip signal -> live contentDescription, stateDescription, and shorthand
            // contentDescription update in place.
            val iconNode = root.collect { it.contentDescription == "No signal" }.single()
            wifiOn = true
            statusText = "Connected to HomeNet"
            flush()

            val wifiInfo1 = infoFor(provider, wifiNode)!!
            assertEquals("Turn off Wi-Fi", wifiInfo1.contentDescription)
            assertEquals("Connected", wifiInfo1.stateDescription)
            assertEquals("Signal full", infoFor(provider, iconNode)!!.contentDescription)

            // 4. clearAndSetSemantics stops children from merging or being exposed as children.
            val ratingNode =
                root.collect { it.contentDescription == "Rating: 4 of 5 stars" }.single()
            val ratingInfo = infoFor(provider, ratingNode)!!
            assertEquals("Rating: 4 of 5 stars", ratingInfo.contentDescription)
            assertNull(ratingInfo.text)
            assertEquals(0, ratingInfo.childCount)
            val starsText =
                root.collect { it is TextNode && it.text.toString() == "★★★★☆" }.single()
            assertNull(infoFor(provider, starsText))

            // 5. Empty clearAndSetSemantics hides decorative subtree completely.
            val decorativeText =
                root.collect { it is TextNode && it.text.toString() == "Decorative glyph" }.single()
            assertNull(infoFor(provider, decorativeText))
            assertTrue(
                provider
                    .findAccessibilityNodeInfosByText(
                        "Decorative",
                        AccessibilityNodeProvider.HOST_VIEW_ID,
                    )
                    .orEmpty()
                    .isEmpty()
            )

            // 6. semantics(mergeDescendants = true) merges children on non-clickable Row.
            val mergedRow = root.collect { it.mergeDescendants }.single()
            val mergedInfo = infoFor(provider, mergedRow)!!
            assertEquals("Battery, 85%", mergedInfo.text)
            assertEquals(0, mergedInfo.childCount)
        } finally {
            owner.dispose()
        }
    }

    @Test
    fun lazyItemsReportCollectionItemInfoWhileForRowsInColumnDoNot() {
        val listItems = listOf("Alpha", "Beta", "Gamma")
        val rowItems = listOf("Chip 0", "Chip 1")
        val gridItems = listOf("G0", "G1", "G2", "G3")
        val forItems = listOf("For A", "For B")

        val owner = host.setContent {
            Column(Modifier.fillMaxSize()) {
                LazyColumn(listItems, modifier = Modifier.fillMaxWidth().height(150.dp)) { item ->
                    Text(item, modifier = Modifier.height(40.dp))
                }
                LazyRow(rowItems, modifier = Modifier.fillMaxWidth().height(50.dp)) { item ->
                    Text(item, modifier = Modifier.width(80.dp).height(40.dp))
                }
                LazyVerticalGrid(
                    gridItems,
                    columns = 2,
                    modifier = Modifier.fillMaxWidth().height(120.dp),
                ) { item ->
                    Text(item, modifier = Modifier.height(40.dp))
                }
                Column {
                    For(forItems) { item ->
                        Text(item)
                    }
                }
            }
        }
        try {
            flush()
            layout(width = 400, height = 600)
            val provider = host.accessibilityNodeProvider
            val root = host.root!!

            fun nodeWithText(t: String): LNode =
                root.collect { it is TextNode && it.text.toString() == t }.single()

            // LazyColumn items report rowIndex = index, columnIndex = 0.
            for ((index, label) in listItems.withIndex()) {
                val info = infoFor(provider, nodeWithText(label))!!
                val itemInfo = info.collectionItemInfo
                assertNotNull(itemInfo, "LazyColumn item '$label' must have CollectionItemInfo")
                assertEquals(index, itemInfo.rowIndex)
                assertEquals(0, itemInfo.columnIndex)
                assertEquals(1, itemInfo.rowSpan)
                assertEquals(1, itemInfo.columnSpan)
            }

            // LazyRow items report rowIndex = 0, columnIndex = index.
            for ((index, label) in rowItems.withIndex()) {
                val info = infoFor(provider, nodeWithText(label))!!
                val itemInfo = info.collectionItemInfo
                assertNotNull(itemInfo, "LazyRow item '$label' must have CollectionItemInfo")
                assertEquals(0, itemInfo.rowIndex)
                assertEquals(index, itemInfo.columnIndex)
            }

            // LazyVerticalGrid (2 columns) items report rowIndex = index / 2, columnIndex = index %
            // 2.
            for ((index, label) in gridItems.withIndex()) {
                val info = infoFor(provider, nodeWithText(label))!!
                val itemInfo = info.collectionItemInfo
                assertNotNull(
                    itemInfo,
                    "LazyVerticalGrid item '$label' must have CollectionItemInfo",
                )
                assertEquals(index / 2, itemInfo.rowIndex)
                assertEquals(index % 2, itemInfo.columnIndex)
            }

            // For rows inside a plain Column do NOT report CollectionItemInfo.
            for (label in forItems) {
                val info = infoFor(provider, nodeWithText(label))!!
                assertNull(
                    info.collectionItemInfo,
                    "For row '$label' inside Column must not report CollectionItemInfo",
                )
            }
        } finally {
            owner.dispose()
        }
    }

    @Test
    fun indeterminateProgressKeepsProgressRoleWithoutRangeInfo() {
        val owner = host.setContent {
            Column {
                Box(Modifier.size(100.dp, 4.dp).semantics { role = LNode.ROLE_PROGRESS })
                CircularProgress()
            }
        }
        try {
            flush()
            layout()
            val provider = host.accessibilityNodeProvider
            val root = host.root!!
            val progressNodes = root.collect { it.role == LNode.ROLE_PROGRESS }
            assertEquals(2, progressNodes.size)
            for (node in progressNodes) {
                val info = infoFor(provider, node)!!
                assertEquals("android.widget.ProgressBar", info.className)
                assertNull(info.rangeInfo)
            }

            // Setting a determinate range populates RangeInfo; clearing it back to null keeps
            // ProgressBar without RangeInfo.
            val first = progressNodes[0]
            first.rangeInfo = floatArrayOf(0.5f, 0f, 1f)
            assertNotNull(infoFor(provider, first)!!.rangeInfo)
            first.rangeInfo = null
            val cleared = infoFor(provider, first)!!
            assertEquals("android.widget.ProgressBar", cleared.className)
            assertNull(cleared.rangeInfo)
        } finally {
            owner.dispose()
        }
    }

    @Test
    fun passwordTextFieldReportsIsPasswordAndNeverExposesItsText() {
        val pwState = TextState("s3cr3t!").apply { edit { select(0, length) } }
        val customMaskState = TextState("hunter2")
        val owner = host.setContent {
            Column {
                TextField(
                    pwState,
                    modifier = Modifier.contentDescription("Account password"),
                    keyboardOptions = KeyboardOptions(type = KeyboardType.Password),
                    placeholder = { Text("At least 6 characters") },
                    outputTransformation = PasswordTransformation,
                )
                TextField(
                    customMaskState,
                    outputTransformation = PasswordTransformation('*'),
                )
            }
        }
        try {
            flush()
            layout()
            val provider = host.accessibilityNodeProvider
            val root = host.root!!
            val fields = root.collect { it is TextFieldNode }.map { it as TextFieldNode }
            assertEquals(2, fields.size)

            for (field in fields) {
                val info = infoFor(provider, field)!!
                assertTrue(info.isPassword)
                assertNull(
                    info.text,
                    "Password field must never expose raw or bullet text in AccessibilityNodeInfo.text",
                )
                assertFalse(
                    info.actionList.contains(AccessibilityNodeInfo.AccessibilityAction.ACTION_COPY)
                )
                assertFalse(
                    info.actionList.contains(AccessibilityNodeInfo.AccessibilityAction.ACTION_CUT)
                )
                assertTrue(
                    info.actionList.contains(AccessibilityNodeInfo.AccessibilityAction.ACTION_PASTE)
                )
                assertFalse(
                    provider.performAction(
                        field.accessibilityId(),
                        AccessibilityNodeInfo.ACTION_COPY,
                        null,
                    )
                )
                assertFalse(
                    provider.performAction(
                        field.accessibilityId(),
                        AccessibilityNodeInfo.ACTION_CUT,
                        null,
                    )
                )
            }

            val firstField = fields[0]
            val firstInfo = infoFor(provider, firstField)!!
            assertEquals("Account password", firstInfo.contentDescription)
            assertEquals("At least 6 characters", firstInfo.hintText)
            assertFalse(firstInfo.isShowingHintText)

            // Searching by the secret text or bullets must never match the password field.
            assertTrue(
                provider
                    .findAccessibilityNodeInfosByText(
                        "s3cr3t",
                        AccessibilityNodeProvider.HOST_VIEW_ID,
                    )
                    .orEmpty()
                    .isEmpty()
            )
            assertTrue(
                provider
                    .findAccessibilityNodeInfosByText(
                        "hunter2",
                        AccessibilityNodeProvider.HOST_VIEW_ID,
                    )
                    .orEmpty()
                    .isEmpty()
            )
            assertTrue(
                provider
                    .findAccessibilityNodeInfosByText(
                        "\u2022",
                        AccessibilityNodeProvider.HOST_VIEW_ID,
                    )
                    .orEmpty()
                    .isEmpty()
            )

            // ACTION_SET_TEXT and ACTION_SET_SELECTION events on a password field never carry
            // beforeText or event.text.
            parent.events.clear()
            val setTextArgs =
                Bundle().apply {
                    putCharSequence(
                        AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                        "newPass99",
                    )
                }
            assertTrue(
                provider.performAction(
                    firstField.accessibilityId(),
                    AccessibilityNodeInfo.ACTION_SET_TEXT,
                    setTextArgs,
                )
            )
            assertEquals("newPass99", pwState.text)
            assertNull(infoFor(provider, firstField)!!.text)
            val textEvent =
                parent.events.single { it.eventType == AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED }
            assertTrue(textEvent.isPassword)
            assertNull(textEvent.beforeText)
            assertTrue(textEvent.text.isEmpty())

            parent.events.clear()
            val selArgs =
                Bundle().apply {
                    putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, 0)
                    putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, 4)
                }
            assertTrue(
                provider.performAction(
                    firstField.accessibilityId(),
                    AccessibilityNodeInfo.ACTION_SET_SELECTION,
                    selArgs,
                )
            )
            val selEvent =
                parent.events.single {
                    it.eventType == AccessibilityEvent.TYPE_VIEW_TEXT_SELECTION_CHANGED
                }
            assertTrue(selEvent.isPassword)
            assertTrue(selEvent.text.isEmpty())
        } finally {
            owner.dispose()
        }
    }

    @Test
    fun disabledStateFlippingOnUnstyledControlSendsContentChangeEvent() {
        var enabled by signal(true)
        val owner = host.setContent {
            ButtonBase(onClick = {}, style = Style.None, enabled = enabled) {
                Text("Submit")
            }
        }
        try {
            flush()
            layout()
            val provider = host.accessibilityNodeProvider
            val btn = host.root!!.collect { it.role == LNode.ROLE_BUTTON }.single()
            assertTrue(infoFor(provider, btn)!!.isEnabled)

            // Clear initial mount events, then flip enabled on the unstyled ButtonBase (neither
            // layout nor draw changes).
            ShadowLooper.runUiThreadTasksIncludingDelayedTasks()
            parent.events.clear()

            enabled = false
            flush()
            assertFalse(infoFor(provider, btn)!!.isEnabled)
            ShadowLooper.runUiThreadTasksIncludingDelayedTasks()
            assertTrue(
                parent.events.any {
                    it.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
                },
                "Flipping enabled=false on an unstyled control must emit TYPE_WINDOW_CONTENT_CHANGED",
            )

            parent.events.clear()
            enabled = true
            flush()
            assertTrue(infoFor(provider, btn)!!.isEnabled)
            ShadowLooper.runUiThreadTasksIncludingDelayedTasks()
            assertTrue(
                parent.events.any {
                    it.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
                },
                "Flipping enabled=true on an unstyled control must emit TYPE_WINDOW_CONTENT_CHANGED",
            )
        } finally {
            owner.dispose()
        }
    }

    @Test
    fun tabListRoleExposesTabWidgetAndCollectionSemantics() {
        val root = LNode(LNode.COLUMN)
        val tabBar = LNode(LNode.ROW).apply { role = LNode.ROLE_TAB_LIST }
        val tabs =
            listOf("All", "Active", "Done").mapIndexed { index, label ->
                LNode(LNode.BOX).apply {
                    width = 80
                    height = 48
                    clickable(LNode.ROLE_TAB) {}
                    selected = index == 1
                    append(TextNode(label, style))
                }
            }
        tabs.forEach { tabBar.append(it) }

        val verticalRail = LNode(LNode.COLUMN).apply { role = LNode.ROLE_TAB_LIST }
        val railTabs =
            listOf("Inbox", "Archive").mapIndexed { index, label ->
                LNode(LNode.BOX).apply {
                    width = 80
                    height = 48
                    clickable(LNode.ROLE_TAB) {}
                    selected = index == 0
                    append(TextNode(label, style))
                }
            }
        railTabs.forEach { verticalRail.append(it) }

        root.append(tabBar)
        root.append(verticalRail)

        val provider = mount(root)

        val barInfo = infoFor(provider, tabBar)!!
        assertEquals("android.widget.TabWidget", barInfo.className)
        val barCollection = assertNotNull(barInfo.collectionInfo)
        assertEquals(1, barCollection.rowCount)
        assertEquals(3, barCollection.columnCount)
        assertEquals(
            AccessibilityNodeInfo.CollectionInfo.SELECTION_MODE_SINGLE,
            barCollection.selectionMode,
        )

        tabs.forEachIndexed { index, tabNode ->
            val itemInfo = infoFor(provider, tabNode)!!
            val itemCollection = assertNotNull(itemInfo.collectionItemInfo)
            assertEquals(0, itemCollection.rowIndex)
            assertEquals(index, itemCollection.columnIndex)
            @Suppress("DEPRECATION") assertEquals(index == 1, itemCollection.isSelected)
        }

        val railInfo = infoFor(provider, verticalRail)!!
        assertEquals("android.widget.TabWidget", railInfo.className)
        val railCollection = assertNotNull(railInfo.collectionInfo)
        assertEquals(2, railCollection.rowCount)
        assertEquals(1, railCollection.columnCount)
        railTabs.forEachIndexed { index, tabNode ->
            val itemCollection = assertNotNull(infoFor(provider, tabNode)!!.collectionItemInfo)
            assertEquals(index, itemCollection.rowIndex)
            assertEquals(0, itemCollection.columnIndex)
        }
    }
}
