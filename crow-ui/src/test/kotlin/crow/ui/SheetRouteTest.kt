@file:OptIn(crow.signals.SignalInspection::class)

package crow.ui

import crow.router.Presentation
import crow.router.Route
import crow.router.RouteSpec
import crow.router.RouteTable
import crow.router.Router
import crow.router.RouterHost
import crow.router.routeConfig
import crow.runtime.NavTransition
import crow.runtime.Once
import crow.runtime.Ui
import crow.runtime.invokeUi
import crow.signals.Signal
import crow.signals.SignalInspection
import crow.signals.onCleanup
import crow.signals.renderEffect
import crow.signals.signal
import crow.signals.subscriberCount
import crow.ui.node.LNode
import crow.ui.node.TextNode
import crow.ui.node.offsetY
import crow.ui.test.headless
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

private sealed interface SheetTestRoute : Route {
    data object Home : SheetTestRoute {
        override val url: String = "/"
    }

    data object FirstSheet : SheetTestRoute {
        override val url: String = "/first"
    }

    data object SecondSheet : SheetTestRoute {
        override val url: String = "/second"
    }

    data object GuardedSheet : SheetTestRoute {
        override val url: String = "/guarded"
    }
}

@RunWith(RobolectricTestRunner::class)
class SheetRouteTest {

    private fun buildRouter(
        guardedAllowed: Signal<Boolean> = signal(true),
        tracked: Signal<Int>? = null,
        disposed: MutableList<String> = mutableListOf(),
        onHomeTap: () -> Unit = {},
    ): Router {
        val homeSpec =
            RouteSpec(
                id = "home",
                pattern = "/",
                type = SheetTestRoute.Home::class,
                decode = { _, _, _ -> SheetTestRoute.Home },
                identity = { it },
                render = { _, scope ->
                    invokeUi(
                        {
                            Box(Modifier.fillMaxSize()) {
                                Box(Modifier.size(160.dp, 60.dp).clickable { onHomeTap() }) {
                                    Text("Home Action")
                                }
                            }
                        },
                        scope,
                    )
                },
            )
        val firstSpec =
            RouteSpec(
                id = "first",
                pattern = "/first",
                type = SheetTestRoute.FirstSheet::class,
                config = routeConfig { presentation = Presentation.Sheet },
                decode = { _, _, _ -> SheetTestRoute.FirstSheet },
                identity = { it },
                render = { _, scope ->
                    invokeUi(
                        {
                            if (tracked != null) {
                                renderEffect({ tracked.value }) { _, _ -> }
                            }
                            onCleanup { disposed += "first" }
                            Column(Modifier.fillMaxSize().padding(16.dp)) {
                                Text("First Sheet")
                            }
                        },
                        scope,
                    )
                },
            )
        val secondSpec =
            RouteSpec(
                id = "second",
                pattern = "/second",
                type = SheetTestRoute.SecondSheet::class,
                config = routeConfig { presentation = Presentation.Sheet },
                decode = { _, _, _ -> SheetTestRoute.SecondSheet },
                identity = { it },
                render = { _, scope ->
                    invokeUi(
                        {
                            onCleanup { disposed += "second" }
                            Column(Modifier.fillMaxSize().padding(16.dp)) {
                                Text("Second Sheet")
                            }
                        },
                        scope,
                    )
                },
            )
        val guardedSpec =
            RouteSpec(
                id = "guarded",
                pattern = "/guarded",
                type = SheetTestRoute.GuardedSheet::class,
                config =
                    routeConfig {
                        presentation = Presentation.Sheet
                        guard = { guardedAllowed.value }
                    },
                decode = { _, _, _ -> SheetTestRoute.GuardedSheet },
                identity = { it },
                render = { _, scope ->
                    invokeUi(
                        {
                            if (tracked != null) {
                                renderEffect({ tracked.value }) { _, _ -> }
                            }
                            onCleanup { disposed += "guarded" }
                            Column(Modifier.fillMaxSize().padding(16.dp)) {
                                Text("Guarded Sheet")
                            }
                        },
                        scope,
                    )
                },
            )
        val table =
            RouteTable(
                pages = listOf(homeSpec, firstSpec, secondSpec, guardedSpec),
                initial = SheetTestRoute.Home,
            )
        return Router(table = table, onDenied = { SheetTestRoute.Home })
    }

    @Ui
    private fun TestHost(@Once router: Router, @Once transition: NavTransition? = null) {
        Box(Modifier.fillMaxSize()) {
            RouterHost(
                router = router,
                transition = transition,
                present = { presentation, content ->
                    when (presentation) {
                        Presentation.Sheet -> {
                            val state = routeSheetState()
                            SheetBase(state = state, onDismissRequest = { state.hide() }) {
                                Box(Modifier.fillMaxSize().background(0xFFFFFFFF.toInt())) {
                                    content()
                                }
                            }
                        }
                        else -> content()
                    }
                },
            )
        }
    }

    private fun textNode(root: LNode, label: String): LNode? {
        if (root is TextNode && root.text.toString() == label) return root
        for (i in 0 until root.childCount) {
            textNode(root.child(i), label)?.let {
                return it
            }
        }
        return null
    }

    private fun screenY(node: LNode): Float {
        var y = 0f
        var cur: LNode? = node
        while (cur != null) {
            y += cur.y + cur.offsetY + cur.layerProperties()[2]
            cur = cur.parent
        }
        return y
    }

    @Test
    fun scrimTapDismissesOnlyTopStackedSheet() {
        val disposed = mutableListOf<String>()
        val router = buildRouter(disposed = disposed)
        headless(widthDp = 400, heightDp = 800, density = 1f) { TestHost(router) }
            .use { app ->
                app.settle()
                router.push(SheetTestRoute.FirstSheet)
                app.settle()
                router.push(SheetTestRoute.SecondSheet)
                app.settle()

                assertEquals(SheetTestRoute.SecondSheet, router.current)
                assertNotNull(app.findOrNull("Second Sheet"))

                // Tap scrim above the Medium sheet (y = 50 dp).
                app.tap(200f, 50f)
                app.settle()

                assertEquals(
                    SheetTestRoute.FirstSheet,
                    router.current,
                    "dismissing top sheet must pop only that entry, keeping FirstSheet",
                )
                assertEquals(listOf("second"), disposed)
                assertNull(app.findOrNull("Second Sheet"))
                assertNotNull(app.findOrNull("First Sheet"))
            }
    }

    @Test
    fun dragDownDismissesOnlyTopStackedSheet() {
        val disposed = mutableListOf<String>()
        val router = buildRouter(disposed = disposed)
        headless(widthDp = 400, heightDp = 800, density = 1f) { TestHost(router) }
            .use { app ->
                app.settle()
                router.push(SheetTestRoute.FirstSheet)
                app.settle()
                router.push(SheetTestRoute.SecondSheet)
                app.settle()

                // Fling/drag down from Medium detent (y = 440) toward bottom (y = 780).
                app.drag(200f, 440f, 200f, 780f, steps = 8)
                app.settle()

                assertEquals(SheetTestRoute.FirstSheet, router.current)
                assertEquals(listOf("second"), disposed)
                assertNull(app.findOrNull("Second Sheet"))
                assertNotNull(app.findOrNull("First Sheet"))
            }
    }

    @Test
    fun backPressDismissesOnlyTopStackedSheet() {
        val disposed = mutableListOf<String>()
        val router = buildRouter(disposed = disposed)
        headless(widthDp = 400, heightDp = 800, density = 1f) { TestHost(router) }
            .use { app ->
                app.settle()
                router.push(SheetTestRoute.FirstSheet)
                app.settle()
                router.push(SheetTestRoute.SecondSheet)
                app.settle()

                app.back()
                app.settle()

                assertEquals(SheetTestRoute.FirstSheet, router.current)
                assertEquals(listOf("second"), disposed)
                assertNull(app.findOrNull("Second Sheet"))
                assertNotNull(app.findOrNull("First Sheet"))
            }
    }

    @Test
    fun routerBackAnimatesSheetDownUnblocksHomeAndDisposesOnSettle() {
        verifyProgrammaticExit(transition = null, exitAction = { it.back() })
    }

    @Test
    fun routerBackAnimatesSheetDownWithSlideNavTransition() {
        verifyProgrammaticExit(transition = SlideNavTransition(), exitAction = { it.back() })
    }

    @Test
    fun routerDismissAnimatesSheetDownAndDisposes() {
        verifyProgrammaticExit(transition = SlideNavTransition(), exitAction = { it.dismiss() })
    }

    private fun verifyProgrammaticExit(
        transition: NavTransition?,
        exitAction: (Router) -> Unit,
    ) {
        val tracked = signal(0)
        val disposed = mutableListOf<String>()
        var homeTaps = 0
        val router =
            buildRouter(
                tracked = tracked,
                disposed = disposed,
                onHomeTap = { homeTaps++ },
            )
        headless(widthDp = 400, heightDp = 800, density = 1f) {
                TestHost(router, transition = transition)
            }
            .use { app ->
                app.settle()
                router.push(SheetTestRoute.FirstSheet)
                app.settle()

                val sheetText = checkNotNull(textNode(app.root, "First Sheet"))
                val openY = screenY(sheetText)
                assertEquals(1, subscriberCount(tracked))

                exitAction(router)
                app.frame(dtMillis = 16L)
                app.frame(dtMillis = 32L)
                app.frame(dtMillis = 32L)

                val midExitNode =
                    assertNotNull(
                        textNode(app.root, "First Sheet"),
                        "sheet must stay mounted while sliding down instead of snapping out",
                    )
                val midY = screenY(midExitNode)
                assertTrue(
                    midY > openY + 10f,
                    "sheet must animate downward toward windowHeight: openY=$openY, midY=$midY",
                )
                assertTrue(
                    "first" !in disposed,
                    "route entry must not dispose before sheet finishes hiding",
                )

                // Screen underneath must already be unblocked while the sheet slides away.
                app.tap(50f, 30f)
                assertEquals(
                    1,
                    homeTaps,
                    "screen below exiting sheet must be interactive right away",
                )

                app.settle()
                assertNull(textNode(app.root, "First Sheet"), "sheet must unmount after settling")
                assertEquals(listOf("first"), disposed)
                assertEquals(0, subscriberCount(tracked), "zero reactive leaks after sheet exit")
            }
    }

    @Test
    fun guardDenialAnimatesSheetDownAndDisposes() {
        val allowed = signal(true)
        val tracked = signal(0)
        val disposed = mutableListOf<String>()
        val router = buildRouter(guardedAllowed = allowed, tracked = tracked, disposed = disposed)
        headless(widthDp = 400, heightDp = 800, density = 1f) {
                TestHost(router, transition = SlideNavTransition())
            }
            .use { app ->
                app.settle()
                router.push(SheetTestRoute.GuardedSheet)
                app.settle()

                val sheetText = checkNotNull(textNode(app.root, "Guarded Sheet"))
                val openY = screenY(sheetText)

                allowed.value = false
                app.frame(dtMillis = 16L)
                app.frame(dtMillis = 32L)
                app.frame(dtMillis = 32L)

                val midExitNode = assertNotNull(textNode(app.root, "Guarded Sheet"))
                val midY = screenY(midExitNode)
                assertTrue(
                    midY > openY + 10f,
                    "guard-dismissed sheet must animate downward: openY=$openY, midY=$midY",
                )

                app.settle()
                assertNull(textNode(app.root, "Guarded Sheet"))
                assertEquals(listOf("guarded"), disposed)
                assertEquals(0, subscriberCount(tracked))
            }
    }

    @Test
    fun popWhileSheetIsStillRisingAnimatesDownBeforeDisposing() {
        val tracked = signal(0)
        val disposed = mutableListOf<String>()
        val router = buildRouter(tracked = tracked, disposed = disposed)
        headless(widthDp = 400, heightDp = 800, density = 1f) { TestHost(router) }
            .use { app ->
                app.settle()
                router.push(SheetTestRoute.FirstSheet)
                // Two frames: the sheet is on screen but still rising (no detent settled yet).
                app.frame(dtMillis = 16L)
                app.frame(dtMillis = 16L)
                assertNotNull(textNode(app.root, "First Sheet"))

                router.back()
                app.frame(dtMillis = 16L)
                assertNotNull(
                    textNode(app.root, "First Sheet"),
                    "a sheet popped mid-rise must slide back down, not vanish",
                )
                assertTrue("first" !in disposed, "the entry must outlive the exit animation")

                app.settle()
                assertNull(textNode(app.root, "First Sheet"))
                assertEquals(listOf("first"), disposed)
                assertEquals(0, subscriberCount(tracked))
            }
    }

    @Test
    fun popBeforeFirstLayoutDisposesCleanlyWithNoLeakedGhost() {
        val tracked = signal(0)
        val disposed = mutableListOf<String>()
        val router = buildRouter(tracked = tracked, disposed = disposed)
        headless(widthDp = 400, heightDp = 800, density = 1f) { TestHost(router) }
            .use { app ->
                app.settle()

                // Push and mount the sheet (before any layout frame runs), then pop immediately.
                router.push(SheetTestRoute.FirstSheet)
                crow.signals.flush()
                assertEquals(
                    1,
                    subscriberCount(tracked),
                    "sheet should be mounted before first layout",
                )
                router.back()
                crow.signals.flush()

                assertEquals(SheetTestRoute.Home, router.current)
                assertEquals(
                    listOf("first"),
                    disposed,
                    "popped sheet before layout must dispose immediately",
                )
                assertNull(textNode(app.root, "First Sheet"))
                assertEquals(
                    0,
                    subscriberCount(tracked),
                    "pop before layout must leak zero subscribers",
                )
            }
    }
}
