package crow.ui.node

import android.content.Context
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
import crow.runtime.BackStack
import crow.runtime.NavHost
import crow.signals.Reactivity
import crow.signals.Scheduler
import crow.signals.flush
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.ui.AnchorRef
import crow.ui.Box
import crow.ui.Column
import crow.ui.DialogBase
import crow.ui.Modifier
import crow.ui.OverlayProperties
import crow.ui.PopupBase
import crow.ui.Text
import crow.ui.anchor
import crow.ui.clickable
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.height
import crow.ui.setContent
import crow.ui.size
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows

@RunWith(RobolectricTestRunner::class)
class OverlayAccessibilityTest {
    private lateinit var context: Context
    private lateinit var parent: RecordingParent
    private lateinit var host: CrowView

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

    private fun layout(width: Int = 400, height: Int = 600) {
        val ws = View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY)
        val hs = View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY)
        host.measure(ws, hs)
        host.layout(0, 0, width, height)
    }

    private fun infoFor(provider: AccessibilityNodeProvider, node: LNode): AccessibilityNodeInfo? {
        provider.createAccessibilityNodeInfo(AccessibilityNodeProvider.HOST_VIEW_ID)
        val id = node.accessibilityId()
        if (id == 0) return null
        return provider.createAccessibilityNodeInfo(id)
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

    private fun LNode.findClickableWithText(label: String): LNode = collect { n ->
        n.onClick != null &&
            n.collect { it is TextNode && it.text.toString() == label }.isNotEmpty()
    }
        .single()

    @Test
    fun modalOverlayExposesPaneTitleFiresEventsInOrderHidesBelowAndRestoresFocus() {
        var show by signal(false)
        val owner = host.setContent {
            Column(Modifier.fillMaxSize()) {
                Box(Modifier.fillMaxWidth().height(80.dp).clickable {}) { Text("Behind") }
                Box(Modifier.fillMaxWidth().height(80.dp).clickable { show = true }) {
                    Text("Open dialog")
                }
            }
            DialogBase(
                show,
                onDismissRequest = { show = false },
                properties = OverlayProperties(paneTitle = "Discard draft"),
            ) {
                Column(Modifier.size(200.dp, 120.dp)) {
                    Text("Dialog body")
                    Box(Modifier.size(100.dp, 48.dp).clickable { show = false }) { Text("Cancel") }
                }
            }
        }
        try {
            flush()
            layout()
            val provider = host.accessibilityNodeProvider
            val root = host.root!!
            val behindBtn = root.findClickableWithText("Behind")
            val openBtn = root.findClickableWithText("Open dialog")

            assertNotNull(infoFor(provider, behindBtn))
            assertNotNull(infoFor(provider, openBtn))
            val openBtnId = openBtn.accessibilityId()

            // Put accessibility focus on the opener button before opening the dialog.
            assertTrue(
                provider.performAction(
                    openBtnId,
                    AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS,
                    null,
                )
            )
            assertEquals(
                "Open dialog",
                provider.findFocus(AccessibilityNodeInfo.FOCUS_ACCESSIBILITY)?.text,
            )

            // Open the modal dialog.
            parent.events.clear()
            show = true
            flush()
            layout()

            // Pane entry node exposes paneTitle.
            val entryNode = root.collect { it is OverlayEntryNode }.single()
            val entryInfo = infoFor(provider, entryNode)
            assertNotNull(entryInfo, "Overlay entry node must be exposed in accessibility tree")
            assertEquals("Discard draft", entryInfo.paneTitle)

            // Nodes below the modal are absent from the accessibility tree and search.
            assertNull(infoFor(provider, behindBtn))
            assertNull(infoFor(provider, openBtn))
            assertTrue(
                provider
                    .findAccessibilityNodeInfosByText(
                        "Behind",
                        AccessibilityNodeProvider.HOST_VIEW_ID,
                    )
                    .orEmpty()
                    .isEmpty()
            )
            assertTrue(
                provider
                    .findAccessibilityNodeInfosByText(
                        "Open dialog",
                        AccessibilityNodeProvider.HOST_VIEW_ID,
                    )
                    .orEmpty()
                    .isEmpty()
            )
            assertEquals(
                1,
                provider
                    .findAccessibilityNodeInfosByText(
                        "Cancel",
                        AccessibilityNodeProvider.HOST_VIEW_ID,
                    )
                    .orEmpty()
                    .size,
            )

            // PANE_APPEARED fired on TYPE_WINDOW_STATE_CHANGED (as Views and Compose send it) after
            // stale focus was cleared.
            val focusClearedIdx =
                parent.events.indexOfFirst {
                    it.eventType == AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUS_CLEARED
                }
            val appearedIdx =
                parent.events.indexOfFirst {
                    it.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
                        (it.contentChangeTypes and
                            AccessibilityEvent.CONTENT_CHANGE_TYPE_PANE_APPEARED) != 0
                }
            assertTrue(appearedIdx >= 0, "Expected CONTENT_CHANGE_TYPE_PANE_APPEARED event")
            assertTrue(
                focusClearedIdx in 0 until appearedIdx,
                "Stale focus should clear before PANE_APPEARED",
            )
            assertEquals(
                listOf("Discard draft"),
                parent.events[appearedIdx].text.map { it.toString() },
            )

            // Hovering on the scrim outside the dialog does not hit the full-window entry node or
            // nodes below.
            parent.events.clear()
            val now = SystemClock.uptimeMillis()
            val hoverScrim = MotionEvent.obtain(now, now, MotionEvent.ACTION_HOVER_ENTER, 5f, 5f, 0)
            host.dispatchGenericMotionEvent(hoverScrim)
            hoverScrim.recycle()
            assertTrue(
                parent.events.none { it.eventType == AccessibilityEvent.TYPE_VIEW_HOVER_ENTER },
                "Hovering on the scrim must not focus the OverlayEntryNode or content below",
            )

            // Move accessibility focus to Cancel inside the dialog, then close the dialog.
            val cancelBtn = root.findClickableWithText("Cancel")
            assertNotNull(infoFor(provider, cancelBtn))
            assertTrue(
                provider.performAction(
                    cancelBtn.accessibilityId(),
                    AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS,
                    null,
                )
            )
            assertEquals(
                "Cancel",
                provider.findFocus(AccessibilityNodeInfo.FOCUS_ACCESSIBILITY)?.text,
            )

            parent.events.clear()
            show = false
            flush()
            layout()

            // Nodes below are back; dialog nodes are gone.
            assertNotNull(infoFor(provider, behindBtn))
            assertNotNull(infoFor(provider, openBtn))
            assertNull(infoFor(provider, entryNode))
            assertNull(infoFor(provider, cancelBtn))

            // Events fired in order: PANE_DISAPPEARED, then TYPE_VIEW_ACCESSIBILITY_FOCUSED on
            // opener.
            val disappearedIdx =
                parent.events.indexOfFirst {
                    it.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
                        (it.contentChangeTypes and
                            AccessibilityEvent.CONTENT_CHANGE_TYPE_PANE_DISAPPEARED) != 0
                }
            val restoredFocusIdx =
                parent.events.indexOfLast {
                    it.eventType == AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUSED
                }
            assertTrue(disappearedIdx >= 0, "Expected CONTENT_CHANGE_TYPE_PANE_DISAPPEARED event")
            assertTrue(
                restoredFocusIdx > disappearedIdx,
                "Accessibility focus restore must follow PANE_DISAPPEARED",
            )
            assertEquals(
                listOf("Discard draft"),
                parent.events[disappearedIdx].text.map { it.toString() },
            )

            // Accessibility focus is restored to the original opener button.
            assertEquals(
                "Open dialog",
                provider.findFocus(AccessibilityNodeInfo.FOCUS_ACCESSIBILITY)?.text,
            )
        } finally {
            owner.dispose()
        }
    }

    @Test
    fun nestedOverlaysRestoreAccessibilityFocusAlongOpenerChainWhenOuterClosesFirst() {
        var showA by signal(false)
        var showB by signal(false)
        val owner = host.setContent {
            Column(Modifier.fillMaxSize()) {
                Box(Modifier.size(120.dp, 48.dp).clickable { showA = true }) { Text("Open A") }
            }
            DialogBase(
                showA,
                onDismissRequest = { showA = false },
                properties = OverlayProperties(paneTitle = "Dialog A"),
            ) {
                Box(Modifier.size(120.dp, 48.dp).clickable { showB = true }) { Text("Open B") }
                DialogBase(
                    showB,
                    onDismissRequest = { showB = false },
                    properties = OverlayProperties(paneTitle = "Dialog B"),
                ) {
                    Box(Modifier.size(120.dp, 48.dp).clickable { showB = false }) { Text("Done") }
                }
            }
        }
        try {
            flush()
            layout()
            val provider = host.accessibilityNodeProvider
            val root = host.root!!
            val openA = root.findClickableWithText("Open A")
            assertNotNull(infoFor(provider, openA))
            assertTrue(
                provider.performAction(
                    openA.accessibilityId(),
                    AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS,
                    null,
                )
            )

            // Open A, focus "Open B" inside A.
            showA = true
            flush()
            layout()
            val openB = root.findClickableWithText("Open B")
            assertNotNull(infoFor(provider, openB))
            assertTrue(
                provider.performAction(
                    openB.accessibilityId(),
                    AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS,
                    null,
                )
            )

            // Open B from inside A, focus "Done" inside B.
            showB = true
            flush()
            layout()
            val done = root.findClickableWithText("Done")
            assertNotNull(infoFor(provider, done))
            assertTrue(
                provider.performAction(
                    done.accessibilityId(),
                    AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS,
                    null,
                )
            )

            // Close B first -> focus restores to "Open B" inside A.
            showB = false
            flush()
            layout()
            assertEquals(
                "Open B",
                provider.findFocus(AccessibilityNodeInfo.FOCUS_ACCESSIBILITY)?.text,
            )

            // Reopen B, focus "Done", then close A while B is still open!
            showB = true
            flush()
            layout()
            val done2 = root.findClickableWithText("Done")
            assertNotNull(infoFor(provider, done2))
            assertTrue(
                provider.performAction(
                    done2.accessibilityId(),
                    AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS,
                    null,
                )
            )

            // Closing A tears down its child B; "Open B" is gone, so focus falls back along the
            // opener chain to "Open A".
            showA = false
            flush()
            layout()
            assertEquals(
                "Open A",
                provider.findFocus(AccessibilityNodeInfo.FOCUS_ACCESSIBILITY)?.text,
            )
        } finally {
            owner.dispose()
        }
    }

    @Test
    fun nonModalPopupWithPaneTitleKeepsBelowReachableAndRespectsMovedFocus() {
        val anchor = AnchorRef()
        var open by signal(false)
        val owner = host.setContent {
            Column(Modifier.fillMaxSize()) {
                Box(Modifier.size(120.dp, 48.dp).anchor(anchor).clickable { open = true }) {
                    Text("Menu")
                }
                Box(Modifier.size(120.dp, 48.dp).clickable {}) { Text("Other") }
            }
            PopupBase(
                open,
                anchor,
                onDismissRequest = { open = false },
                properties =
                    OverlayProperties(
                        modal = false,
                        consumeOutsideTaps = false,
                        paneTitle = "Actions",
                    ),
            ) {
                Box(Modifier.size(120.dp, 48.dp).clickable { open = false }) { Text("Copy") }
            }
        }
        try {
            flush()
            layout()
            val provider = host.accessibilityNodeProvider
            val root = host.root!!
            val menuBtn = root.findClickableWithText("Menu")
            val otherBtn = root.findClickableWithText("Other")
            assertNotNull(infoFor(provider, menuBtn))
            assertNotNull(infoFor(provider, otherBtn))
            assertTrue(
                provider.performAction(
                    menuBtn.accessibilityId(),
                    AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS,
                    null,
                )
            )

            parent.events.clear()
            open = true
            flush()
            layout()

            // Pane title exposed and PANE_APPEARED fired; nodes below remain exposed because
            // non-modal.
            val entryNode = root.collect { it is OverlayEntryNode }.single()
            assertEquals("Actions", infoFor(provider, entryNode)?.paneTitle)
            assertNotNull(infoFor(provider, otherBtn))
            assertTrue(
                parent.events.any {
                    it.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
                        (it.contentChangeTypes and
                            AccessibilityEvent.CONTENT_CHANGE_TYPE_PANE_APPEARED) != 0
                }
            )

            // User moves accessibility focus to "Other" outside the non-modal popup.
            assertTrue(
                provider.performAction(
                    otherBtn.accessibilityId(),
                    AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS,
                    null,
                )
            )

            // Closing the popup fires PANE_DISAPPEARED but does not yank focus away from "Other".
            parent.events.clear()
            open = false
            flush()
            layout()
            assertTrue(
                parent.events.any {
                    it.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
                        (it.contentChangeTypes and
                            AccessibilityEvent.CONTENT_CHANGE_TYPE_PANE_DISAPPEARED) != 0
                }
            )
            assertEquals(
                "Other",
                provider.findFocus(AccessibilityNodeInfo.FOCUS_ACCESSIBILITY)?.text,
            )
        } finally {
            owner.dispose()
        }
    }

    @Test
    fun coveredScreensDialogFiresDisappearedWhenCoveredAndAppearedWhenRevealed() {
        val stack = BackStack("home")
        val owner = host.setContent {
            NavHost(stack) { route ->
                Text("Screen $route")
                if (route == "home") {
                    DialogBase(
                        open = true,
                        onDismissRequest = {},
                        properties = OverlayProperties(paneTitle = "Home dialog"),
                    ) {
                        Text("Inside home dialog")
                    }
                }
            }
        }
        try {
            flush()
            layout()
            val provider = host.accessibilityNodeProvider
            val root = host.root!!
            val entryNode = root.collect { it is OverlayEntryNode }.single()
            assertEquals("Home dialog", infoFor(provider, entryNode)?.paneTitle)

            // Push an opaque screen on top -> home's dialog hides and fires PANE_DISAPPEARED.
            parent.events.clear()
            stack.push("details")
            flush()
            layout()
            assertNull(infoFor(provider, entryNode))
            assertTrue(
                parent.events.any {
                    it.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
                        (it.contentChangeTypes and
                            AccessibilityEvent.CONTENT_CHANGE_TYPE_PANE_DISAPPEARED) != 0
                }
            )

            // Pop back to home -> dialog is revealed and fires PANE_APPEARED.
            parent.events.clear()
            stack.pop()
            flush()
            layout()
            assertEquals("Home dialog", infoFor(provider, entryNode)?.paneTitle)
            assertTrue(
                parent.events.any {
                    it.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
                        (it.contentChangeTypes and
                            AccessibilityEvent.CONTENT_CHANGE_TYPE_PANE_APPEARED) != 0
                }
            )
        } finally {
            owner.dispose()
        }
    }
}
