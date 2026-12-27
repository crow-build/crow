package crow.ui

import android.view.View
import androidx.test.core.app.ApplicationProvider
import crow.motion.FrameClock
import crow.motion.Motion
import crow.runtime.PanelMode
import crow.runtime.PanelState
import crow.runtime.TabSet
import crow.signals.flush
import crow.signals.onCleanup
import crow.ui.node.CrowView
import crow.ui.node.LNode
import crow.ui.node.layerScrimAlpha
import crow.ui.node.layerTranslationX
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class PanelsHostTest {

    private fun layoutHost(host: CrowView, widthPx: Int, heightPx: Int) {
        host.measure(
            View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(heightPx, View.MeasureSpec.EXACTLY),
        )
        host.layout(0, 0, widthPx, heightPx)
        flush()
        // Second layout pass picks up reactive margin/mode updates triggered by onSizeChanged.
        host.measure(
            View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(heightPx, View.MeasureSpec.EXACTLY),
        )
        host.layout(0, 0, widthPx, heightPx)
        flush()
    }

    @Test
    fun panelsHostAdaptsBetweenSingleDualAndTripleWithoutRemountingAnyPanel() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val host = CrowView(ctx)
        val density = ctx.resources.displayMetrics.density
        val state =
            PanelState<String, String, String>(
                main = "Folders",
                detail = "Email-7",
                extra = "Thread-Info",
                mode = PanelMode.Single,
            )
        var mainMounts = 0
        var detailMounts = 0
        var extraMounts = 0
        var anyDisposed = 0

        host.setContent {
            PanelsHost(
                state = state,
                dualBreakpoint = 600.dp,
                tripleBreakpoint = 1040.dp,
                mainWeight = 0.30f,
                extraWeight = 0.25f,
                transition = null,
                main = { title ->
                    mainMounts++
                    onCleanup { anyDisposed++ }
                    Box(Modifier.fillMaxSize()) { Text(title) }
                },
                detail = { title ->
                    detailMounts++
                    onCleanup { anyDisposed++ }
                    Box(Modifier.fillMaxSize()) { Text(title) }
                },
                extra = { title ->
                    extraMounts++
                    onCleanup { anyDisposed++ }
                    Box(Modifier.fillMaxSize()) { Text(title) }
                },
            )
        }

        // Compact phone width (400dp) -> Single mode.
        layoutHost(host, (400 * density).toInt(), (800 * density).toInt())
        assertEquals(PanelMode.Single, state.mode)
        assertEquals(1, mainMounts)
        assertEquals(1, detailMounts)
        assertEquals(1, extraMounts)
        assertEquals(0, anyDisposed)

        // Medium tablet width (800dp) -> Dual mode, zero remounts!
        layoutHost(host, (800 * density).toInt(), (800 * density).toInt())
        assertEquals(PanelMode.Dual, state.mode)
        assertEquals(1, mainMounts)
        assertEquals(1, detailMounts)
        assertEquals(1, extraMounts)
        assertEquals(0, anyDisposed)

        // Expanded large-tablet width (1200dp) -> Triple mode, zero remounts!
        layoutHost(host, (1200 * density).toInt(), (800 * density).toInt())
        assertEquals(PanelMode.Triple, state.mode)
        assertEquals(1, mainMounts)
        assertEquals(1, detailMounts)
        assertEquals(1, extraMounts)
        assertEquals(0, anyDisposed)

        // Collapse back to phone width (380dp) -> Single mode, still zero remounts!
        layoutHost(host, (380 * density).toInt(), (800 * density).toInt())
        assertEquals(PanelMode.Single, state.mode)
        assertEquals(1, mainMounts)
        assertEquals(1, detailMounts)
        assertEquals(1, extraMounts)
        assertEquals(0, anyDisposed)
    }

    private fun findByText(node: LNode, text: String): LNode? {
        if (node is crow.ui.node.TextNode && node.text == text) return node
        for (c in node.children.orEmpty()) {
            findByText(c, text)?.let {
                return it
            }
        }
        return null
    }

    @Test
    fun panelsHostMountsEachSlotInItsOwnInsetContainerWithDistinctSideBySideBounds() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val host = CrowView(ctx)
        val density = ctx.resources.displayMetrics.density
        val state =
            PanelState<String, String, String>(
                main = "MainPane",
                detail = "DetailPane",
                extra = "ExtraPane",
                mode = PanelMode.Triple,
            )

        host.setContent {
            PanelsHost(
                state = state,
                dualBreakpoint = 600.dp,
                tripleBreakpoint = 1000.dp,
                mainWeight = 0.30f,
                extraWeight = 0.25f,
                transition = null,
                main = { title -> Box(Modifier.fillMaxSize()) { Text(title) } },
                detail = { title -> Box(Modifier.fillMaxSize()) { Text(title) } },
                extra = { title -> Box(Modifier.fillMaxSize()) { Text(title) } },
            )
        }

        // Triple mode at 1200dp: Main = [0..360), Detail = [360..900), Extra = [900..1200).
        val w1200 = (1200 * density).toInt()
        val h800 = (800 * density).toInt()
        layoutHost(host, w1200, h800)
        assertEquals(PanelMode.Triple, state.mode)

        val root = host.root!!
        val mainBox = findByText(root, "MainPane")!!.parent!!
        val detailBox = findByText(root, "DetailPane")!!.parent!!
        val extraBox = findByText(root, "ExtraPane")!!.parent!!

        val mainPos = IntArray(2).also { mainBox.positionInRoot(it) }
        val detailPos = IntArray(2).also { detailBox.positionInRoot(it) }
        val extraPos = IntArray(2).also { extraBox.positionInRoot(it) }

        val mainW = (w1200 * 0.30f).toInt()
        val extraW = (w1200 * 0.25f).toInt()
        assertEquals(0, mainPos[0], "Main starts at left edge")
        assertEquals(mainW, mainBox.measuredWidth, "Main takes 30% width")
        assertEquals(mainW, detailPos[0], "Detail starts right after Main")
        assertEquals(
            w1200 - mainW - extraW,
            detailBox.measuredWidth,
            "Detail takes remaining 45% width",
        )
        assertEquals(w1200 - extraW, extraPos[0], "Extra starts at 75%")
        assertEquals(extraW, extraBox.measuredWidth, "Extra takes 25% width")
    }

    @Test
    fun panelsHostResetsSingleModeLayerTransformsWhenResizingToDual() {
        val prevClock = Motion.clock
        val clock =
            object : FrameClock {
                var now = 1_000_000_000L
                val pending = ArrayList<(Long) -> Unit>()

                override fun requestFrame(onFrame: (Long) -> Unit) {
                    pending += onFrame
                }

                fun settle() {
                    var count = 0
                    while (pending.isNotEmpty() && count < 240) {
                        now += 16_000_000L
                        val batch = pending.toList()
                        pending.clear()
                        for (l in batch) l(now)
                        flush()
                        count++
                    }
                }
            }
        Motion.clock = clock
        Motion.timeScale = 1f
        try {
            val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
            val host = CrowView(ctx)
            val density = ctx.resources.displayMetrics.density
            val state =
                PanelState<String, String, String>(
                    main = "Inbox",
                    detail = null,
                    extra = null,
                    mode = PanelMode.Single,
                )

            host.setContent {
                PanelsHost(
                    state = state,
                    dualBreakpoint = 600.dp,
                    tripleBreakpoint = 1040.dp,
                    transition = CupertinoSlideTransition(),
                    main = { title -> Box(Modifier.fillMaxSize()) { Text(title) } },
                    detail = { title -> Box(Modifier.fillMaxSize()) { Text(title) } },
                    extra = { title -> Box(Modifier.fillMaxSize()) { Text(title) } },
                )
            }

            // Start in Single mode (400dp) and push Detail over Main so Main animates Cover
            // (parallax + scrim).
            layoutHost(host, (400 * density).toInt(), (800 * density).toInt())
            state.setDetail("Msg-1")
            flush()
            layoutHost(host, (400 * density).toInt(), (800 * density).toInt())
            clock.settle()

            // Resize to Dual mode (800dp): Main must wake up untransformed (tx == 0, scrim == 0)!
            layoutHost(host, (800 * density).toInt(), (800 * density).toInt())
            assertEquals(PanelMode.Dual, state.mode)
            val mainBox = findByText(host.root!!, "Inbox")!!.parent!!
            assertTrue(
                abs(mainBox.layerTranslationX) < 0.5f,
                "Main tx reset on Single->Dual, was ${mainBox.layerTranslationX}",
            )
            assertTrue(
                mainBox.layerScrimAlpha < 0.001f,
                "Main scrim reset on Single->Dual, was ${mainBox.layerScrimAlpha}",
            )
        } finally {
            Motion.clock = prevClock
        }
    }

    @Test
    fun tabSetHostSwitchesActiveTabsAndKeepsTabsMounted() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val host = CrowView(ctx)
        val tabs = TabSet(listOf("t1" to "Tab One", "t2" to "Tab Two"))
        val mounts = HashMap<String, Int>()

        host.setContent {
            TabSetHost(tabs) { key, route ->
                mounts[key] = (mounts[key] ?: 0) + 1
                Box(Modifier.fillMaxSize()) { Text(route) }
            }
        }
        layoutHost(host, 400, 600)
        assertEquals(1, mounts["t1"])
        assertEquals(null, mounts["t2"])

        assertTrue(tabs.activate("t2"))
        flush()
        assertEquals(1, mounts["t2"])

        assertTrue(tabs.activate("t1"))
        flush()
        assertEquals(
            1,
            mounts["t1"],
            "Switching back to t1 reuses dormant Owner without remounting",
        )
    }
}
