package crow.ui

import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeProvider
import crow.motion.Spring
import crow.runtime.BackEdge
import crow.runtime.BackEvent
import crow.runtime.BackStack
import crow.runtime.For
import crow.runtime.LocalNavTransition
import crow.runtime.NavHost
import crow.runtime.TextState
import crow.signals.SignalInspection
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.signals.subscriberCount
import crow.ui.node.TextFieldNode
import crow.ui.test.headless
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@OptIn(SignalInspection::class)
@RunWith(RobolectricTestRunner::class)
class Track1MotionAndGesturesTest {

    @Test
    fun customModifierNodeSupportsLifecycleDrawLayerSemanticsAndZeroLeaks() {
        var attached = 0
        var detached = 0
        var placedW = 0
        val alphaSig = signal(0.5f)
        var mounted by signal(true)

        val customNode =
            object : CustomModifierNode {
                override fun ModifierScope.attach() {
                    attached++
                    padding(start = 8.dp, top = 4.dp, end = 8.dp, bottom = 4.dp)
                    onPlaced { _, _, w, _ -> placedW = w }
                    graphicsLayer { alpha = alphaSig.value }
                    semantics { contentDescription = "CustomBadge" }
                    onDetach { detached++ }
                }
            }

        headless(widthDp = 300, heightDp = 160, density = 1f) {
                if (mounted) {
                    Box(Modifier.size(120.dp, 48.dp).custom(customNode)) {
                        Text("Custom")
                    }
                }
            }
            .use { app ->
                app.settle()
                assertEquals(1, attached)
                assertEquals(0, detached)
                assertEquals(120, placedW)
                assertTrue(subscriberCount(alphaSig) > 0)
                assertNotNull(app.findOrNull("CustomBadge"))

                alphaSig.value = 0.9f
                app.settle()

                mounted = false
                app.settle()
                assertEquals(1, detached)
                assertEquals(0, subscriberCount(alphaSig))
            }
    }

    @Test
    fun reorderableItemDragsAcrossSiblingAndExposesTalkBackMoveActions() {
        var items by signal(listOf("Alpha", "Beta", "Gamma"))
        val state =
            ReorderableState<String>(
                orientation = Orientation.Vertical,
                onMove = { from, to ->
                    val list = items.toMutableList()
                    val fi = list.indexOf(from)
                    val ti = list.indexOf(to)
                    if (fi >= 0 && ti >= 0 && fi != ti) {
                        val item = list.removeAt(fi)
                        list.add(ti, item)
                        items = list
                    }
                },
            )

        headless(widthDp = 320, heightDp = 300, density = 1f) {
                Column(Modifier.fillMaxWidth()) {
                    For(items, key = { it }) { item ->
                        Box(Modifier.fillMaxWidth().height(60.dp).reorderableItem(item, state)) {
                            Text(item)
                        }
                    }
                }
            }
            .use { app ->
                app.settle()
                assertEquals(listOf("Alpha", "Beta", "Gamma"), items)

                // Drag "Alpha" (center y=30) downward past touch slop + "Beta" midpoint (y=90 ->
                // drag to y=140).
                app.drag(fromXDp = 120f, fromYDp = 30f, toXDp = 120f, toYDp = 140f, steps = 12)
                app.settle()
                assertEquals(listOf("Beta", "Alpha", "Gamma"), items)
                assertNull(state.draggingKey.peek())

                // Programmatic / TalkBack reorder action moves "Gamma" up.
                assertTrue(state.moveRelative("Gamma", -1))
                app.settle()
                assertEquals(listOf("Beta", "Gamma", "Alpha"), items)

                // Verify TalkBack custom actions exist on item nodes.
                val provider = checkNotNull(app.host.accessibilityNodeProvider)
                val allA11y = collectA11yNodes(provider)
                assertTrue(
                    allA11y.any { info ->
                        info.actionList.any { it.label?.toString() == "Move up" }
                    }
                )
                assertTrue(
                    allA11y.any { info ->
                        info.actionList.any { it.label?.toString() == "Move down" }
                    }
                )
            }
    }

    @Test
    fun animatedForAndAnimateItemHandleInsertReorderExitGhostAndZeroLeaks() {
        var items by signal(listOf("A", "B", "C"))
        val bSignal = signal("B-live")

        headless(widthDp = 320, heightDp = 300, density = 1f) {
                Column(Modifier.fillMaxWidth()) {
                    AnimatedFor(items, key = { it }, transition = VisibilityTransition.Fade) { item
                        ->
                        Box(Modifier.fillMaxWidth().height(40.dp).animateItem()) {
                            if (item == "B") {
                                Text("Item ${bSignal.value}")
                            } else {
                                Text("Item $item")
                            }
                        }
                    }
                }
            }
            .use { app ->
                app.settle()
                assertNotNull(app.findOrNull("Item B-live"))
                assertTrue(subscriberCount(bSignal) > 0)

                // Reorder preserves B's mounted subtree and live binding.
                items = listOf("C", "B", "A")
                app.settle()
                assertNotNull(app.findOrNull("Item B-live"))

                // Insert new item D.
                items = listOf("C", "B", "A", "D")
                app.settle()
                assertNotNull(app.findOrNull("Item D"))

                // Remove B -> becomes inert exit ghost briefly, then disposes with zero leaked
                // subscribers!
                items = listOf("C", "A", "D")
                app.frame(16L)
                app.settle()
                assertNull(app.findOrNull("Item B-live"))
                assertEquals(
                    0,
                    subscriberCount(bSignal),
                    "Exited AnimatedFor item must dispose all subscribers",
                )
            }
    }

    @Test
    fun containerTransformNavTransitionSupportsForwardExpandAndPredictiveBackSeek() {
        val stack = BackStack<String>("list")
        val detailCounter = signal(1)

        headless(widthDp = 360, heightDp = 640, density = 1f) {
                LocalNavTransition(ContainerTransformNavTransition(spring = Spring.Snappy)) {
                    NavHost(stack) { route ->
                        when (route) {
                            "list" ->
                                Box(Modifier.fillMaxSize().padding(24.dp)) {
                                    Box(
                                        Modifier.size(140.dp, 80.dp)
                                            .sharedElement("card-hero")
                                            .clickable { stack.push("detail") }
                                    ) {
                                        Text("Hero Card")
                                    }
                                }
                            "detail" ->
                                Box(Modifier.fillMaxSize()) {
                                    Box(
                                        Modifier.fillMaxWidth()
                                            .height(220.dp)
                                            .sharedElement("card-hero")
                                    ) {
                                        Text("Detail ${detailCounter.value}")
                                    }
                                }
                        }
                    }
                }
            }
            .use { app ->
                app.settle()
                assertNotNull(app.findOrNull("Hero Card"))

                // Push detail screen -> container transform expands from card-hero bounds.
                app.tap("Hero Card")
                app.frames(4)
                app.settle()
                assertNotNull(app.findOrNull("Detail 1"))
                assertTrue(subscriberCount(detailCounter) > 0)

                // Predictive back seek halfway, then commit pop -> settles back to list cleanly.
                val back = checkNotNull(app.host.backDispatcher)
                assertTrue(back.startGesture(BackEvent(progress = 0f, edge = BackEdge.Start)))
                back.gestureProgress(BackEvent(progress = 0.5f, edge = BackEdge.Start))
                app.frame(16L)
                assertTrue(back.commitGesture())
                app.settle()

                assertNotNull(app.findOrNull("Hero Card"))
                assertNull(app.findOrNull("Detail 1"))
                assertEquals(
                    0,
                    subscriberCount(detailCounter),
                    "Popped container-transform screen must not leak",
                )
            }
    }

    @Test
    fun textFieldSelectionHandlesDragSelectionAndSupportClipboardActions() {
        val state = TextState("Hello Crow World")

        headless(widthDp = 360, heightDp = 160, density = 1f) {
                Box(Modifier.fillMaxSize().padding(16.dp)) {
                    TextField(state = state, modifier = Modifier.fillMaxWidth().height(48.dp))
                }
            }
            .use { app ->
                app.settle()
                val fields = ArrayList<TextFieldNode>()
                app.findAll {
                    if (it is TextFieldNode) fields += it
                    false
                }
                val field = fields.single()

                // Focus field and select "Crow" (indices 6..10).
                app.tap(40f, 32f)
                state.edit { select(6, 10) }
                field.stateChanged()
                app.settle()
                assertEquals("Crow", state.text.substring(state.selection.min, state.selection.max))

                // Both start and end selection handle bounds must be valid while focused with
                // selection.
                val startHandle = IntArray(3)
                val endHandle = IntArray(3)
                assertTrue(field.selectionHandleBounds(startHandle = true, startHandle))
                assertTrue(field.selectionHandleBounds(startHandle = false, endHandle))
                assertTrue(
                    endHandle[0] > startHandle[0],
                    "End handle must lie to the right of start handle",
                )
                assertEquals(
                    TextFieldNode.HANDLE_START,
                    field.hitTestSelectionHandle(startHandle[0], startHandle[1]),
                )
                assertEquals(
                    TextFieldNode.HANDLE_END,
                    field.hitTestSelectionHandle(endHandle[0], endHandle[1]),
                )

                // Drag the end handle rightward via real host touch events to expand selection
                // toward "World".
                val pos = IntArray(2)
                field.positionInRoot(pos)
                app.drag(
                    fromXDp = (pos[0] + endHandle[0]).toFloat(),
                    fromYDp = (pos[1] + endHandle[1]).toFloat(),
                    toXDp = (pos[0] + endHandle[0] + 100).toFloat(),
                    toYDp = (pos[1] + endHandle[1]).toFloat(),
                    steps = 8,
                )
                app.settle()
                assertTrue(
                    state.selection.max > 10,
                    "Dragging end handle right must expand selection; got ${state.selection}",
                )

                // Clipboard helpers: copy, selectAll, cut, paste.
                val ctx = app.host.context
                assertTrue(field.selectAll())
                assertEquals(0, state.selection.min)
                assertEquals("Hello Crow World".length, state.selection.max)
                assertTrue(field.copySelection(ctx))
                assertTrue(field.cutSelection(ctx))
                assertEquals("", state.text)
                assertTrue(field.paste(ctx))
                assertEquals("Hello Crow World", state.text)
            }
    }

    private fun collectA11yNodes(provider: AccessibilityNodeProvider): List<AccessibilityNodeInfo> {
        val out = ArrayList<AccessibilityNodeInfo>()
        val getChildId =
            AccessibilityNodeInfo::class.java.getMethod("getChildId", Int::class.javaPrimitiveType)
        fun walk(virtualId: Int) {
            val info = provider.createAccessibilityNodeInfo(virtualId) ?: return
            out += info
            for (i in 0 until info.childCount) {
                val packed = getChildId.invoke(info, i) as Long
                val childVirtualId = (packed shr 32).toInt()
                if (childVirtualId != AccessibilityNodeProvider.HOST_VIEW_ID) {
                    walk(childVirtualId)
                }
            }
        }
        walk(AccessibilityNodeProvider.HOST_VIEW_ID)
        return out
    }
}
