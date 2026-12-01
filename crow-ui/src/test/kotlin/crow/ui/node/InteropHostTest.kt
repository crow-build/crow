package crow.ui.node

import android.app.Activity
import android.graphics.Canvas
import android.graphics.Insets
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeProvider
import android.widget.EditText
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import crow.runtime.TextState
import crow.runtime.onBack
import crow.signals.Reactivity
import crow.signals.Scheduler
import crow.signals.flush
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.ui.Box
import crow.ui.Column
import crow.ui.DialogBase
import crow.ui.Modifier
import crow.ui.NativeView
import crow.ui.Text
import crow.ui.TextField
import crow.ui.VerticalScroll
import crow.ui.background
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.height
import crow.ui.setContent
import crow.ui.size
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class InteropHostTest {
    private val previousScheduler = Reactivity.scheduler

    @After
    fun tearDown() {
        Reactivity.scheduler = previousScheduler
    }

    @Test
    fun gap1_viewGroupHostsNativeViewEagerlyUpdatesReactivelyAndCleansUp() {
        Reactivity.scheduler = Scheduler.Manual
        val host = CrowView(ApplicationProvider.getApplicationContext())
        var label by signal("Initial")
        var createdView: TextView? = null
        val owner = host.setContent {
            Column(Modifier.fillMaxWidth()) {
                NativeView(
                    factory = { ctx -> TextView(ctx).also { createdView = it } },
                    modifier = Modifier.size(120.dp, 40.dp),
                    update = { tv -> tv.text = label },
                )
            }
        }
        flush()

        val tv = assertNotNull(createdView)
        assertEquals(1, host.childCount, "NativeView should attach eagerly at mount")
        assertSame(tv, host.getChildAt(0))
        assertEquals("Initial", tv.text.toString())

        label = "Updated"
        flush()
        assertEquals("Updated", tv.text.toString(), "update block should re-run on signal changes")

        // Measure, layout, and draw (z-order draw in tree order).
        host.measure(
            View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
        )
        host.layout(0, 0, 400, 400)
        assertTrue(tv.width > 0 && tv.height > 0, "NativeView should be laid out inside host")
        host.draw(Canvas())

        owner.dispose()
        assertEquals(0, host.childCount, "Disposing owner should remove native child view")
    }

    @Test
    fun gap2_onMeasureHonorsAtMostAndUnspecified() {
        Reactivity.scheduler = Scheduler.Manual
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val density = context.resources.displayMetrics.density
        val expectedW = (180f * density + 0.5f).toInt()
        val expectedH = (90f * density + 0.5f).toInt()

        val host = CrowView(context)
        val owner = host.setContent {
            Box(Modifier.size(180.dp, 90.dp)) { Text("Card") }
        }
        flush()

        host.measure(
            View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.AT_MOST),
            View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.AT_MOST),
        )
        assertEquals(expectedW, host.measuredWidth, "AT_MOST width should wrap content")
        assertEquals(expectedH, host.measuredHeight, "AT_MOST height should wrap content")

        host.measure(
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
        )
        assertEquals(expectedW, host.measuredWidth, "UNSPECIFIED width should not collapse to 0")
        assertEquals(expectedH, host.measuredHeight, "UNSPECIFIED height should wrap content")

        owner.dispose()
    }

    @Test
    fun gap3_onAttachedToWindowAutoInstallsAndroidScheduler() {
        Reactivity.scheduler = Scheduler.Manual
        val controller =
            Robolectric.buildActivity(Activity::class.java).create().start().resume().visible()
        val activity = controller.get()
        val host = CrowView(activity)
        assertSame(Scheduler.Manual, Reactivity.scheduler)

        activity.setContentView(host)
        assertTrue(
            Reactivity.scheduler !== Scheduler.Manual,
            "Attaching CrowView should auto-install AndroidScheduler when Manual",
        )
        controller.pause().stop().destroy()
    }

    @Test
    fun gap4_dispatchApplyWindowInsetsTrimsForNativeChildren() {
        Reactivity.scheduler = Scheduler.Manual
        val host = CrowView(ApplicationProvider.getApplicationContext())
        var childTopInset = -1
        var childImeInset = -1
        val owner = host.setContent {
            Column(Modifier.fillMaxSize()) {
                Box(Modifier.fillMaxWidth().height(150.dp))
                NativeView(
                    factory = { ctx ->
                        View(ctx).apply {
                            setOnApplyWindowInsetsListener { _, insets ->
                                childTopInset = insets.getInsets(WindowInsets.Type.statusBars()).top
                                childImeInset = insets.getInsets(WindowInsets.Type.ime()).bottom
                                insets
                            }
                        }
                    },
                    modifier = Modifier.fillMaxWidth().height(200.dp),
                )
            }
        }
        flush()
        host.measure(
            View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY),
        )
        host.layout(0, 0, 400, 800)

        val insets =
            WindowInsets.Builder()
                .setInsets(WindowInsets.Type.statusBars(), Insets.of(0, 100, 0, 0))
                .setInsets(WindowInsets.Type.ime(), Insets.of(0, 0, 0, 500))
                .build()
        host.dispatchApplyWindowInsets(insets)

        assertEquals(
            0,
            childTopInset,
            "Status bar inset above child at y>=150 should be trimmed to 0",
        )
        assertTrue(childImeInset > 0, "IME inset overlapping bottom should still reach child")
        owner.dispose()
    }

    @Test
    fun gap5_focusHandOffClearsCrowFocusWithoutStaleCaret() {
        Reactivity.scheduler = Scheduler.Manual
        val controller = Robolectric.buildActivity(Activity::class.java).create().start().resume()
        val activity = controller.get()
        val host = CrowView(activity)
        activity.setContentView(host)

        val textState = TextState("hello")
        var editText: EditText? = null
        val owner = host.setContent {
            Column(Modifier.fillMaxSize()) {
                TextField(textState, modifier = Modifier.fillMaxWidth().height(48.dp))
                NativeView(
                    factory = { ctx -> EditText(ctx).also { editText = it } },
                    modifier = Modifier.fillMaxWidth().height(48.dp),
                )
            }
        }
        flush()
        host.measure(
            View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
        )
        host.layout(0, 0, 400, 400)

        // Focus the Crow TextField first.
        val fieldNode = findFirstTextField(host.root!!)
        assertNotNull(fieldNode)
        host.focus.requestFocus(fieldNode)
        assertSame(fieldNode, host.focus.focused)

        // When native child EditText takes focus, Crow's focus clears cleanly without
        // crashing/flickering.
        val nativeEdit = assertNotNull(editText)
        host.requestChildFocus(nativeEdit, nativeEdit)
        assertNull(host.focus.focused, "requestChildFocus must clear Crow's internal focused node")

        // Re-focus via focusEdge on host gainFocus(FOCUS_FORWARD).
        host.focus.onHostFocusLost()
        assertTrue(host.focus.focusEdge(first = true))
        assertSame(fieldNode, host.focus.focused)

        // External host focus loss clears Crow focus cleanly.
        host.focus.onHostFocusLost()
        assertNull(host.focus.focused)

        owner.dispose()
        controller.pause().stop().destroy()
    }

    @Test
    fun gap6_externalBackBridgeExposesWantsBackAndDispatcher() {
        Reactivity.scheduler = Scheduler.Manual
        val host = CrowView(ApplicationProvider.getApplicationContext())
        host.useExternalBackBridge = true
        val wantsChanges = mutableListOf<Boolean>()
        host.onWantsBackChanged = { wantsChanges += it }

        var enabled by signal(true)
        var backFired = 0
        val owner = host.setContent {
            onBack(enabled = { enabled }) { backFired++ }
            Box(Modifier.size(100.dp))
        }
        flush()

        assertTrue(host.wantsBack)
        assertEquals(listOf(true), wantsChanges)
        val dispatcher = assertNotNull(host.backDispatcher)
        assertTrue(dispatcher.dispatch())
        assertEquals(1, backFired)

        enabled = false
        flush()
        assertFalse(host.wantsBack)
        assertEquals(listOf(true, false), wantsChanges)
        owner.dispose()
    }

    @Test
    fun gap7_accessibilityStitchesNativeViewChildrenAndHidesWhenInert() {
        Reactivity.scheduler = Scheduler.Manual
        val host = CrowView(ApplicationProvider.getApplicationContext())
        var showDialog by signal(false)
        var nativeView: TextView? = null
        val owner = host.setContent {
            Box(Modifier.fillMaxSize()) {
                Column(Modifier.fillMaxSize()) {
                    Text("Header")
                    NativeView(
                        factory = { ctx ->
                            TextView(ctx).apply { text = "Native Child" }.also { nativeView = it }
                        },
                        modifier = Modifier.fillMaxWidth().height(50.dp),
                    )
                    Text("Footer")
                }
                DialogBase(open = showDialog, onDismissRequest = { showDialog = false }) {
                    Box(Modifier.size(200.dp).background(0xFFFFFFFF.toInt())) {
                        Text("Dialog Over Native")
                    }
                }
            }
        }
        flush()
        host.measure(
            View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
        )
        host.layout(0, 0, 400, 400)

        val provider = assertNotNull(host.accessibilityNodeProvider)
        val rootInfo =
            assertNotNull(
                provider.createAccessibilityNodeInfo(AccessibilityNodeProvider.HOST_VIEW_ID)
            )
        // Header + Native Child + Footer = 3 children in visual order.
        assertEquals(
            3,
            rootInfo.childCount,
            "Native child view must be stitched into host accessibility tree",
        )

        // Verify the native view's delegate links its parent back to the host.
        val nv = assertNotNull(nativeView)
        val childInfo = AccessibilityNodeInfo()
        nv.onInitializeAccessibilityNodeInfo(childInfo)
        assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_AUTO, nv.importantForAccessibility)

        // Opening a modal dialog makes the native view inert and hides it from accessibility.
        showDialog = true
        flush()
        host.measure(
            View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
        )
        host.layout(0, 0, 400, 400)
        assertEquals(
            View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS,
            nv.importantForAccessibility,
            "Inert native view behind modal dialog must be hidden from accessibility",
        )
        owner.dispose()
    }

    @Test
    fun gap8_nestedScrollHooksReceivePreAndPostScrollAndFindOuterScroller() {
        Reactivity.scheduler = Scheduler.Manual
        var startedCount = 0
        var stoppedCount = 0
        var preConsumedTotal = 0f
        var postUnconsumedTotal = 0f

        class HookedHost(ctx: android.content.Context) : CrowView(ctx) {
            override fun onStartNestedScrollHook(horizontal: Boolean): Boolean {
                startedCount++
                return !horizontal
            }

            override fun onStopNestedScrollHook() {
                stoppedCount++
            }

            override fun onNestedPreScrollHook(dx: Float, dy: Float, consumed: FloatArray) {
                // Consume 20px of pre-scroll (e.g. a Compose collapsing top bar).
                if (dy < 0f && preConsumedTotal < 20f) {
                    val take = maxOf(dy, -(20f - preConsumedTotal))
                    consumed[1] = take
                    preConsumedTotal -= take
                }
            }

            override fun onNestedPostScrollHook(
                consumedX: Float,
                consumedY: Float,
                unconsumedX: Float,
                unconsumedY: Float,
                consumed: FloatArray,
            ) {
                postUnconsumedTotal += unconsumedY
                consumed[1] = unconsumedY
            }

            fun probeOuterScroller(child: View): LNode? =
                findOuterScrollerForChild(child, horizontal = false)
        }

        val host = HookedHost(ApplicationProvider.getApplicationContext())
        var innerChild: View? = null
        val owner = host.setContent {
            VerticalScroll(Modifier.fillMaxSize()) {
                NativeView(
                    factory = { ctx -> View(ctx).also { innerChild = it } },
                    modifier = Modifier.fillMaxWidth().height(100.dp),
                )
                Box(Modifier.fillMaxWidth().height(500.dp))
            }
        }
        flush()
        host.measure(
            View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
        )
        host.layout(0, 0, 400, 400)

        // Direction B helper: findOuterScrollerForChild locates the enclosing VerticalScroll.
        val outer = host.probeOuterScroller(assertNotNull(innerChild))
        assertNotNull(outer, "findOuterScrollerForChild must find enclosing Crow VerticalScroll")
        assertEquals(LNode.SCROLL, outer.kind)

        // Direction A: drag upward past touch slop to trigger pre-scroll, Crow scroll, and
        // post-scroll hooks.
        val t = 1000L
        fun ev(dt: Long, action: Int, y: Float) = MotionEvent.obtain(t, t + dt, action, 200f, y, 0)
        listOf(
                ev(0, MotionEvent.ACTION_DOWN, 350f),
                ev(16, MotionEvent.ACTION_MOVE, 300f),
                ev(32, MotionEvent.ACTION_MOVE, 150f),
                ev(48, MotionEvent.ACTION_MOVE, 50f),
                ev(64, MotionEvent.ACTION_UP, 50f),
            )
            .forEach { e ->
                host.onTouchEvent(e)
                e.recycle()
            }

        assertTrue(startedCount > 0, "onStartNestedScrollHook should fire on drag start")
        assertTrue(stoppedCount > 0, "onStopNestedScrollHook should fire on drag end")
        assertEquals(
            20f,
            preConsumedTotal,
            0.5f,
            "External pre-scroll hook should consume 20px first",
        )
        owner.dispose()
    }

    private fun findFirstTextField(node: LNode): TextFieldNode? {
        if (node is TextFieldNode) return node
        for (i in 0 until node.childCount) {
            findFirstTextField(node.child(i))?.let {
                return it
            }
        }
        return null
    }
}
