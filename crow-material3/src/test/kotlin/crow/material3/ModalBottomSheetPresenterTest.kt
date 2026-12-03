package crow.material3

import crow.router.Presentation
import crow.router.Route
import crow.router.RouteSpec
import crow.router.RouteTable
import crow.router.Router
import crow.router.RouterHost
import crow.router.routeConfig
import crow.runtime.invokeUi
import crow.ui.Box
import crow.ui.Column
import crow.ui.Modifier
import crow.ui.Text
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.node.LNode
import crow.ui.node.TextNode
import crow.ui.padding
import crow.ui.test.headless
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

private sealed interface M3SheetRoute : Route {
    data object Home : M3SheetRoute {
        override val url: String = "/"
    }

    data object Filter : M3SheetRoute {
        override val url: String = "/filter"
    }
}

@RunWith(RobolectricTestRunner::class)
class ModalBottomSheetPresenterTest {
    private fun buildRouter(): Router {
        val home =
            RouteSpec(
                id = "home",
                pattern = "/",
                type = M3SheetRoute.Home::class,
                decode = { _, _, _ -> M3SheetRoute.Home },
                identity = { it },
                render = { _, scope ->
                    invokeUi({ Box(Modifier.fillMaxSize()) { Text("M3 Home") } }, scope)
                },
            )
        val filter =
            RouteSpec(
                id = "filter",
                pattern = "/filter",
                type = M3SheetRoute.Filter::class,
                config = routeConfig { presentation = Presentation.Sheet },
                decode = { _, _, _ -> M3SheetRoute.Filter },
                identity = { it },
                render = { _, scope ->
                    invokeUi(
                        {
                            Column(Modifier.fillMaxSize().padding(16.dp)) {
                                Text("M3 Sheet Content")
                            }
                        },
                        scope,
                    )
                },
            )
        return Router(RouteTable(listOf(home, filter), initial = M3SheetRoute.Home))
    }

    private fun textNode(root: LNode, label: String): LNode? {
        if (root is TextNode && root.text.toString() == label) return root
        for (i in 0 until root.childCount) textNode(root.child(i), label)?.let {
            return it
        }
        return null
    }

    private fun screenY(node: LNode): Float {
        val pos = IntArray(2)
        node.positionInRoot(pos)
        return pos[1].toFloat()
    }

    @Test
    fun presentsSheetRouteWithDragHandleAndSyncsBothDismissDirections() {
        val router = buildRouter()
        headless(widthDp = 400, heightDp = 800, density = 1f) {
                MaterialTheme {
                    Box(Modifier.fillMaxSize()) {
                        RouterHost(
                            router = router,
                            present = { p, content ->
                                when (p) {
                                    Presentation.Sheet ->
                                        ModalBottomSheetPresenter(content = content)
                                    else -> content()
                                }
                            },
                        )
                    }
                }
            }
            .use { app ->
                app.settle()
                assertNull(app.findOrNull("M3 Sheet Content"))

                // Push sheet route and dismiss via scrim tap.
                router.push(M3SheetRoute.Filter)
                app.settle()
                assertNotNull(app.findOrNull("M3 Sheet Content"))
                assertNotNull(app.findOrNull("Drag handle"))

                app.tap(200f, 50f)
                app.settle()
                assertEquals(M3SheetRoute.Home, router.current)
                assertNull(app.findOrNull("M3 Sheet Content"))

                // Push again and dismiss via router.back().
                router.push(M3SheetRoute.Filter)
                app.settle()
                val openNode = checkNotNull(textNode(app.root, "M3 Sheet Content"))
                val openY = screenY(openNode)

                router.back()
                app.frame(dtMillis = 16L)
                app.frame(dtMillis = 32L)
                app.frame(dtMillis = 32L)
                val midNode =
                    assertNotNull(
                        textNode(app.root, "M3 Sheet Content"),
                        "ModalBottomSheetPresenter must animate sheet out on router.back()",
                    )
                assertTrue(
                    screenY(midNode) > openY + 10f,
                    "ModalBottomSheetPresenter sheet must slide downward on router.back()",
                )
                app.settle()
                assertEquals(M3SheetRoute.Home, router.current)
                assertNull(textNode(app.root, "M3 Sheet Content"))
            }
    }
}
