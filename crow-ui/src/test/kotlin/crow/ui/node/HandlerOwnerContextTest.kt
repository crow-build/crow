package crow.ui.node

import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.inputmethod.EditorInfo
import crow.motion.Spring
import crow.runtime.Once
import crow.runtime.TextState
import crow.runtime.Ui
import crow.signals.Owner
import crow.signals.contextOf
import crow.signals.currentOwner
import crow.signals.signal
import crow.signals.subscriberCount
import crow.style.style
import crow.ui.Box
import crow.ui.Column
import crow.ui.DraggableState
import crow.ui.ImeAction
import crow.ui.Modifier
import crow.ui.Orientation
import crow.ui.TextField
import crow.ui.TransformableState
import crow.ui.animateBounds
import crow.ui.background
import crow.ui.clickable
import crow.ui.combinedClickable
import crow.ui.dp
import crow.ui.draggable
import crow.ui.drawBehind
import crow.ui.drawWithContent
import crow.ui.fillMaxWidth
import crow.ui.focusable
import crow.ui.height
import crow.ui.onGloballyPositioned
import crow.ui.onKeyEvent
import crow.ui.onLongPress
import crow.ui.onPlaced
import crow.ui.onSizeChanged
import crow.ui.size
import crow.ui.test.headless
import crow.ui.transformable
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class HandlerOwnerContextTest {

    private val localTag = contextOf<String>("default")

    @Test
    fun drawClickDragKeyAndImeHandlersResolveMountOwnerContexts() {
        val drawSeen = mutableListOf<String>()
        var clickSeen: String? = null
        val dragSeen = mutableListOf<String>()
        var keySeen: String? = null
        var imeSeen: String? = null
        val redrawTick = signal(0)
        val fieldState = TextState("hello")

        headless(widthDp = 240, heightDp = 240, density = 1f) {
                localTag("scoped-value") {
                    Box(
                        Modifier.size(80.dp)
                            .drawBehind {
                                redrawTick.value
                                drawSeen += localTag.current
                            }
                            .clickable { clickSeen = localTag.current }
                            .focusable()
                            .onKeyEvent {
                                keySeen = localTag.current
                                true
                            }
                    )
                    Box(
                        Modifier.size(120.dp, 60.dp)
                            .draggable(
                                state =
                                    DraggableState {
                                        dragSeen += "delta:${localTag.current}"
                                    },
                                orientation = Orientation.Horizontal,
                                startDragImmediately = true,
                                onDragStarted = { dragSeen += "start:${localTag.current}" },
                                onDragStopped = { dragSeen += "stop:${localTag.current}" },
                            )
                    )
                    TextField(
                        state = fieldState,
                        modifier = Modifier.size(120.dp, 40.dp),
                        onImeAction = { action: ImeAction ->
                            imeSeen = "${action.name}:${localTag.current}"
                            true
                        },
                    )
                }
            }
            .use { app ->
                app.settle()
                val bmp = Bitmap.createBitmap(240, 240, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(bmp)
                app.host.draw(canvas)
                assertEquals(setOf("scoped-value"), drawSeen.toSet())
                assertEquals(true, drawSeen.isNotEmpty())

                // Redraw after reactive invalidation still resolves the mount owner's context.
                drawSeen.clear()
                redrawTick.value = 1
                app.settle()
                app.host.draw(canvas)
                assertEquals(setOf("scoped-value"), drawSeen.toSet())
                assertEquals(true, drawSeen.isNotEmpty())

                // Click handler resolves context.
                val clickNode = app.root.child(0)
                clickNode.invokeHandler { clickNode.onClick?.invoke() }
                assertEquals("scoped-value", clickSeen)

                // Key handler resolves context.
                val keyDown = KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A)
                assertEquals(true, clickNode.dispatchKeyEvent(keyDown))
                assertEquals("scoped-value", keySeen)

                // Drag start/delta/stop handlers resolve context.
                val dragNode = app.root.child(1)
                val cx = (dragNode.x + dragNode.measuredWidth / 2f)
                val cy = (dragNode.y + dragNode.measuredHeight / 2f)
                val t0 = 100L
                app.host.dispatchTouchEvent(
                    MotionEvent.obtain(t0, t0, MotionEvent.ACTION_DOWN, cx, cy, 0)
                )
                app.host.dispatchTouchEvent(
                    MotionEvent.obtain(t0, t0 + 16, MotionEvent.ACTION_MOVE, cx + 25f, cy, 0)
                )
                app.host.dispatchTouchEvent(
                    MotionEvent.obtain(t0, t0 + 32, MotionEvent.ACTION_UP, cx + 25f, cy, 0)
                )
                assertEquals(
                    listOf("start:scoped-value", "delta:scoped-value", "stop:scoped-value"),
                    dragSeen,
                )

                // TextField IME action resolves context.
                val fieldNode = app.root.child(2) as TextFieldNode
                app.host.imeAction(fieldNode, EditorInfo.IME_ACTION_DONE)
                assertEquals("Done:scoped-value", imeSeen)
            }
    }

    @Test
    fun drawWithContentTransformLayoutPressAndHoverResolveMountOwnerContexts() {
        val withContentSeen = mutableListOf<String>()
        val backdropReplaySeen = mutableListOf<String>()
        var transformSeen: String? = null
        var placedSeen: String? = null
        var sizeSeen: String? = null
        var globalSeen: String? = null
        var pressedSeen: String? = null
        var hoveredSeen: String? = null
        val tick = signal(0)

        headless(widthDp = 240, heightDp = 240, density = 1f) {
                localTag("inner-scope") {
                    Box(
                        Modifier.size(100.dp)
                            .drawBehind {
                                backdropReplaySeen += localTag.current
                            }
                            .drawWithContent {
                                tick.value
                                withContentSeen += localTag.current
                                drawContent()
                            }
                            .onSizeChanged { _, _ -> sizeSeen = localTag.current }
                            .onPlaced { _, _, _, _ -> placedSeen = localTag.current }
                            .onGloballyPositioned { _, _, _, _ -> globalSeen = localTag.current }
                            .transformable(
                                TransformableState { _, _, _ ->
                                    transformSeen = localTag.current
                                }
                            )
                    )
                }
            }
            .use { app ->
                app.settle()
                assertEquals(setOf("inner-scope"), withContentSeen.toSet())
                assertTrue(withContentSeen.isNotEmpty())
                assertEquals("inner-scope", sizeSeen)
                assertEquals("inner-scope", placedSeen)
                assertEquals("inner-scope", globalSeen)

                // Redraw after reactive invalidation still resolves context in drawWithContent.
                withContentSeen.clear()
                tick.value = 1
                app.settle()
                assertEquals(setOf("inner-scope"), withContentSeen.toSet())
                assertTrue(withContentSeen.isNotEmpty())

                // Direct backdrop replay outside drawReaction.track (used by GlassEngine) still
                // resolves owner context.
                val node = app.root.child(0)
                backdropReplaySeen.clear()
                val bmp = Bitmap.createBitmap(100, 100, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(bmp)
                val out = FloatArray(2)
                node.drawBeneathChild(canvas, 0f, 0f, LNode(LNode.BOX), out)
                assertEquals(listOf("inner-scope"), backdropReplaySeen)

                // Press and hover callbacks resolve mount owner context.
                node.setOnPressedChanged { pressedSeen = "${it}:${localTag.current}" }
                node.addOnHoveredChanged { hoveredSeen = "${it}:${localTag.current}" }
                node.notifyPressed(true)
                node.notifyHovered(true)
                assertEquals("true:inner-scope", pressedSeen)
                assertEquals("true:inner-scope", hoveredSeen)

                // Multi-touch transform callback resolves mount owner context.
                val t0 = SystemClock.uptimeMillis()
                val down0 = MotionEvent.obtain(t0, t0, MotionEvent.ACTION_DOWN, 20f, 50f, 0)
                app.host.dispatchTouchEvent(down0)
                down0.recycle()
                val props =
                    arrayOf(
                        MotionEvent.PointerProperties().apply {
                            id = 0
                            toolType = MotionEvent.TOOL_TYPE_FINGER
                        },
                        MotionEvent.PointerProperties().apply {
                            id = 1
                            toolType = MotionEvent.TOOL_TYPE_FINGER
                        },
                    )
                val coords1 =
                    arrayOf(
                        MotionEvent.PointerCoords().apply {
                            x = 20f
                            y = 50f
                            pressure = 1f
                            size = 1f
                        },
                        MotionEvent.PointerCoords().apply {
                            x = 80f
                            y = 50f
                            pressure = 1f
                            size = 1f
                        },
                    )
                val down1 =
                    MotionEvent.obtain(
                        t0,
                        t0 + 10,
                        MotionEvent.ACTION_POINTER_DOWN or
                            (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),
                        2,
                        props,
                        coords1,
                        0,
                        0,
                        1f,
                        1f,
                        0,
                        0,
                        0,
                        0,
                    )
                app.host.dispatchTouchEvent(down1)
                down1.recycle()
                val coords2 =
                    arrayOf(
                        MotionEvent.PointerCoords().apply {
                            x = 10f
                            y = 50f
                            pressure = 1f
                            size = 1f
                        },
                        MotionEvent.PointerCoords().apply {
                            x = 90f
                            y = 50f
                            pressure = 1f
                            size = 1f
                        },
                    )
                val move =
                    MotionEvent.obtain(
                        t0,
                        t0 + 20,
                        MotionEvent.ACTION_MOVE,
                        2,
                        props,
                        coords2,
                        0,
                        0,
                        1f,
                        1f,
                        0,
                        0,
                        0,
                        0,
                    )
                app.host.dispatchTouchEvent(move)
                move.recycle()
                assertEquals("inner-scope", transformSeen)
            }
    }

    @Test
    @OptIn(crow.signals.SignalInspection::class)
    fun dormantOwnerSnapsAnimateBoundsAndNodeAnimatorWithoutLeaks() {
        val showHeader = signal(false)
        var capturedOwner: Owner? = null

        headless(widthDp = 240, heightDp = 300, density = 1f) {
                capturedOwner = currentOwner()
                Column(Modifier.fillMaxWidth()) {
                    if (showHeader.value) {
                        Box(Modifier.fillMaxWidth().height(80.dp))
                    }
                    Box(Modifier.fillMaxWidth().height(40.dp).animateBounds(Spring.Default))
                }
            }
            .use { app ->
                app.settle()
                val owner = assertNotNull(capturedOwner)
                val targetNode = app.root.child(0).children!!.last()

                // Start an animateBounds spring AND a NodeAnimator background spring.
                showHeader.value = true
                app.frame(dtMillis = 0L)
                assertTrue(
                    targetNode.layerProperties()[2] < -20f,
                    "Expected animateBounds mid-flight offset",
                )
                targetNode.animateBackground(0xFF00FF00.toInt(), Spring.Default)

                // Making owner inactive alone (without isDormant) snaps both animations.
                owner.setActive(false)
                app.frame(dtMillis = 0L)
                app.frame(dtMillis = 16L)
                assertFalse(targetNode.isDormant)
                assertEquals(0f, targetNode.layerProperties()[2], 1e-3f)
                assertEquals(0xFF00FF00.toInt(), targetNode.background)
                assertFalse(app.hasPendingWork(), "Dormant animations must stop requesting frames")
            }

        assertEquals(0, subscriberCount(showHeader))
    }

    @Test
    @OptIn(crow.signals.SignalInspection::class)
    fun inactiveOwnerAloneSnapsNodeAnimatorWithoutIsDormantAndBlocksNewSprings() {
        var capturedOwner: Owner? = null
        val colorSignal = signal(0xFF112233.toInt())
        val animatedStyle = crow.style.style { background { colorSignal.value } }

        headless(widthDp = 200, heightDp = 200, density = 1f) {
                capturedOwner = currentOwner()
                Box(Modifier.size(80.dp).style(animatedStyle))
            }
            .use { app ->
                app.settle()
                val owner = assertNotNull(capturedOwner)
                val targetNode = app.root.child(0)
                assertFalse(targetNode.isDormant)
                assertEquals(0xFF112233.toInt(), targetNode.background)

                // Start a NodeAnimator background spring while owner is active.
                colorSignal.value = 0xFF00FF00.toInt()
                app.frame(dtMillis = 0L)
                app.frame(dtMillis = 16L)
                assertNotEquals(
                    0xFF00FF00.toInt(),
                    targetNode.background,
                    "Expected mid-flight color before owner deactivation",
                )
                assertTrue(app.hasPendingWork())

                // Deactivate owner ALONE (without setting targetNode.isDormant = true).
                owner.setActive(false)
                app.frame(dtMillis = 16L)
                assertFalse(targetNode.isDormant)
                assertEquals(0xFF00FF00.toInt(), targetNode.background)
                assertFalse(
                    app.hasPendingWork(),
                    "NodeAnimator must stop requesting frames on owner.setActive(false) alone",
                )

                // Starting a new NodeAnimator spring while owner is inactive snaps immediately
                // without requesting frames.
                colorSignal.value = 0xFFFF0000.toInt()
                app.frame(dtMillis = 0L)
                assertEquals(0xFFFF0000.toInt(), targetNode.background)
                assertFalse(app.hasPendingWork())

                // Reactivating owner lets future springs animate normally again.
                owner.setActive(true)
                app.frame(dtMillis = 0L)
                colorSignal.value = 0xFF0000FF.toInt()
                app.frame(dtMillis = 0L)
                app.frame(dtMillis = 16L)
                assertNotEquals(0xFF0000FF.toInt(), targetNode.background)
                assertTrue(app.hasPendingWork())
                app.settle()
                assertEquals(0xFF0000FF.toInt(), targetNode.background)
            }

        assertEquals(0, subscriberCount(colorSignal))
    }

    @Test
    @OptIn(crow.signals.SignalInspection::class)
    fun multipleDrawEntriesResolveTheirOwnContextOverridesDuringReactiveRedraw() {
        val tickA = signal(0)
        val tickB = signal(0)
        val drawASeen = mutableListOf<String>()
        val drawBSeen = mutableListOf<String>()
        val withContentSeen = mutableListOf<String>()

        headless(widthDp = 200, heightDp = 200, density = 1f) {
                val modA =
                    localTag("entry-A") {
                        Modifier.size(100.dp).drawBehind {
                            val v = tickA.value
                            drawASeen += "${localTag.current}:$v"
                        }
                    }
                val modAB =
                    localTag("entry-B") {
                        modA.drawBehind {
                            val v = tickB.value
                            drawBSeen += "${localTag.current}:$v"
                        }
                    }
                localTag("entry-C") {
                    Box(
                        modAB.drawWithContent {
                            withContentSeen += localTag.current
                            drawContent()
                        }
                    )
                }
            }
            .use { app ->
                app.settle()
                val bmp = Bitmap.createBitmap(200, 200, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(bmp)
                app.host.draw(canvas)

                assertEquals(setOf("entry-A:0"), drawASeen.toSet())
                assertTrue(drawASeen.isNotEmpty())
                assertEquals(setOf("entry-B:0"), drawBSeen.toSet())
                assertTrue(drawBSeen.isNotEmpty())
                assertEquals(setOf("entry-C"), withContentSeen.toSet())
                assertTrue(withContentSeen.isNotEmpty())

                // Mutate tickA: triggers reactive redraw of the node's single drawReaction;
                // each draw entry must still read its own construction-time context owner.
                drawASeen.clear()
                drawBSeen.clear()
                withContentSeen.clear()
                tickA.value = 1
                app.settle()
                app.host.draw(canvas)

                assertEquals(setOf("entry-A:1"), drawASeen.toSet())
                assertTrue(drawASeen.isNotEmpty(), "Expected redraw after tickA change")
                assertEquals(setOf("entry-B:0"), drawBSeen.toSet())
                assertTrue(drawBSeen.isNotEmpty())
                assertEquals(setOf("entry-C"), withContentSeen.toSet())

                // Mutate tickB: also tracked inside withContextOwner, and preserves all owners.
                drawASeen.clear()
                drawBSeen.clear()
                withContentSeen.clear()
                tickB.value = 2
                app.settle()
                app.host.draw(canvas)

                assertEquals(setOf("entry-A:1"), drawASeen.toSet())
                assertTrue(drawASeen.isNotEmpty(), "Expected redraw after tickB change")
                assertEquals(setOf("entry-B:2"), drawBSeen.toSet())
                assertTrue(drawBSeen.isNotEmpty())
                assertEquals(setOf("entry-C"), withContentSeen.toSet())
            }

        assertEquals(0, subscriberCount(tickA))
        assertEquals(0, subscriberCount(tickB))
    }

    @Test
    fun callerAndChildModifiersOnSameNodeKeepSeparateClickDrawAndHandlerOwners() {
        val callerDrawSeen = mutableListOf<String>()
        val childDrawSeen = mutableListOf<String>()
        var callerClickSeen: String? = null
        var childKeySeen: String? = null
        var childSizeSeen: String? = null

        var reverseClickSeen: String? = null
        var reverseKeySeen: String? = null
        var reverseSizeSeen: String? = null
        var longPressSeen: String? = null

        var combinedClickSeen: String? = null
        var combinedLongSeen: String? = null
        var combinedDoubleSeen: String? = null
        var combinedChildKeySeen: String? = null

        var constantClickSeen: String? = null
        val constantDrawSeen = mutableListOf<String>()

        // Constructed outside any owner: falls back to applySelf's mount owner.
        val unownedConstantModifier =
            Modifier.size(40.dp)
                .drawBehind { constantDrawSeen += localTag.current }
                .clickable { constantClickSeen = localTag.current }

        @Ui
        fun ChildWithOverride(@Once modifier: Modifier) {
            localTag("child") {
                Box(
                    modifier
                        .drawBehind { childDrawSeen += localTag.current }
                        .focusable()
                        .onKeyEvent {
                            childKeySeen = localTag.current
                            true
                        }
                        .onSizeChanged { _, _ -> childSizeSeen = localTag.current }
                )
            }
        }

        @Ui
        fun ChildWithKeyFirst(@Once callerModifier: Modifier) {
            localTag("child-rev") {
                Box(
                    Modifier.size(80.dp)
                        .focusable()
                        .onKeyEvent {
                            reverseKeySeen = localTag.current
                            true
                        }
                        .then(callerModifier)
                )
            }
        }

        // A long press with no click on the node: its owner must not fall back to the child's.
        @Ui
        fun ChildWithLongPress(@Once callerModifier: Modifier) {
            localTag("child-long") {
                Box(
                    Modifier.size(40.dp)
                        .focusable()
                        .onKeyEvent { true }
                        .then(callerModifier)
                )
            }
        }

        @Ui
        fun ChildWithCombined(@Once callerModifier: Modifier) {
            localTag("child-combined") {
                Box(
                    callerModifier
                        .focusable()
                        .onKeyEvent {
                            combinedChildKeySeen = localTag.current
                            true
                        }
                )
            }
        }

        headless(widthDp = 240, heightDp = 320, density = 1f) {
                Column(Modifier.fillMaxWidth()) {
                    localTag("caller") {
                        ChildWithOverride(
                            Modifier.size(80.dp)
                                .drawBehind { callerDrawSeen += localTag.current }
                                .clickable { callerClickSeen = localTag.current }
                        )
                        ChildWithKeyFirst(
                            Modifier.clickable { reverseClickSeen = localTag.current }
                                .onSizeChanged { _, _ -> reverseSizeSeen = localTag.current }
                        )
                        ChildWithCombined(
                            Modifier.size(80.dp)
                                .combinedClickable(
                                    onLongClick = { combinedLongSeen = localTag.current },
                                    onDoubleClick = { combinedDoubleSeen = localTag.current },
                                    onClick = { combinedClickSeen = localTag.current },
                                )
                        )
                    }
                    localTag("mount-fallback") {
                        Box(unownedConstantModifier)
                    }
                    localTag("caller-long") {
                        ChildWithLongPress(Modifier.onLongPress { longPressSeen = localTag.current })
                    }
                }
            }
            .use { app ->
                app.settle()
                val bmp = Bitmap.createBitmap(240, 320, Bitmap.Config.ARGB_8888)
                app.host.draw(Canvas(bmp))

                val column = app.root.child(0)
                val firstBox = column.child(0)
                val reverseBox = column.child(1)
                val combinedBox = column.child(2)
                val constantBox = column.child(3)

                // Caller drawBehind vs child drawBehind on the same node.
                assertEquals(setOf("caller"), callerDrawSeen.toSet())
                assertTrue(callerDrawSeen.isNotEmpty())
                assertEquals(setOf("child"), childDrawSeen.toSet())
                assertTrue(childDrawSeen.isNotEmpty())

                // Tap triggers caller's clickable under caller's owner without clobbering
                // child's onKeyEvent / onSizeChanged owner.
                app.tap(firstBox.x + 40f, firstBox.y + 40f)
                assertEquals("caller", callerClickSeen)
                assertEquals("child", childSizeSeen)
                assertTrue(firstBox.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A)))
                assertEquals("child", childKeySeen)

                // Reverse attachment order: child's onKeyEvent applied first, caller's clickable
                // applied second — neither clobbers the other.
                app.tap(reverseBox.x + 40f, reverseBox.y + 40f)
                assertEquals("caller", reverseClickSeen)
                assertTrue(reverseBox.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_B)))
                assertEquals("child-rev", reverseKeySeen)
                // The caller's size callback, added after the child's key handler took the node's
                // handler owner, still runs under the caller's owner.
                assertEquals("caller", reverseSizeSeen)

                // CombinedClickable: click, long-click, double-click all use caller's owner while
                // child's onKeyEvent on the same node still uses child-combined's owner.
                combinedBox.invokeClickHandler { combinedBox.onClick?.invoke() }
                combinedBox.invokeClickHandler { combinedBox.onLongClick?.invoke() }
                combinedBox.invokeClickHandler { combinedBox.onDoubleClick?.invoke() }
                assertEquals("caller", combinedClickSeen)
                assertEquals("caller", combinedLongSeen)
                assertEquals("caller", combinedDoubleSeen)
                assertTrue(
                    combinedBox.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_C))
                )
                assertEquals("child-combined", combinedChildKeySeen)

                // Constant modifier constructed with no owner falls back to mount owner.
                assertEquals(setOf("mount-fallback"), constantDrawSeen.toSet())
                assertTrue(constantDrawSeen.isNotEmpty())
                app.tap(constantBox.x + 20f, constantBox.y + 20f)
                assertEquals("mount-fallback", constantClickSeen)

                val longBox = column.child(4)
                longBox.invokeClickHandler { longBox.onLongClick?.invoke() }
                assertEquals("caller-long", longPressSeen)
            }
    }
}
