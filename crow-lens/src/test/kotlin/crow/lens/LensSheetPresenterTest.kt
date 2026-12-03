package crow.lens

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

private sealed interface LensSheetRoute : Route {
    data object Home : LensSheetRoute {
        override val url: String = "/"
    }

    data object Details : LensSheetRoute {
        override val url: String = "/details"
    }
}

@RunWith(RobolectricTestRunner::class)
class LensSheetPresenterTest {
    private fun buildRouter(): Router {
        val home =
            RouteSpec(
                id = "home",
                pattern = "/",
                type = LensSheetRoute.Home::class,
                decode = { _, _, _ -> LensSheetRoute.Home },
                identity = { it },
                render = { _, scope ->
                    invokeUi({ Box(Modifier.fillMaxSize()) { Text("Lens Home") } }, scope)
                },
            )
        val details =
            RouteSpec(
                id = "details",
                pattern = "/details",
                type = LensSheetRoute.Details::class,
                config = routeConfig { presentation = Presentation.Sheet },
                decode = { _, _, _ -> LensSheetRoute.Details },
                identity = { it },
                render = { _, scope ->
                    invokeUi(
                        {
                            Column(Modifier.fillMaxSize().padding(16.dp)) {
                                Text("Lens Sheet Content")
                            }
                        },
                        scope,
                    )
                },
            )
        return Router(RouteTable(listOf(home, details), initial = LensSheetRoute.Home))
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
    fun presentsSheetRouteAndSyncsBothDismissDirections() {
        val router = buildRouter()
        headless(widthDp = 400, heightDp = 800, density = 1f) {
                LensTheme {
                    Box(Modifier.fillMaxSize()) {
                        RouterHost(
                            router = router,
                            present = { p, content ->
                                when (p) {
                                    Presentation.Sheet -> LensSheetPresenter(content = content)
                                    else -> content()
                                }
                            },
                        )
                    }
                }
            }
            .use { app ->
                app.settle()
                assertNull(app.findOrNull("Lens Sheet Content"))

                // Push sheet route and dismiss via scrim tap.
                router.push(LensSheetRoute.Details)
                app.settle()
                assertNotNull(app.findOrNull("Lens Sheet Content"))

                app.tap(200f, 50f)
                app.settle()
                assertEquals(LensSheetRoute.Home, router.current)
                assertNull(app.findOrNull("Lens Sheet Content"))

                // Push again and dismiss via router.back().
                router.push(LensSheetRoute.Details)
                app.settle()
                val openNode = checkNotNull(textNode(app.root, "Lens Sheet Content"))
                val openY = screenY(openNode)

                router.back()
                app.frame(dtMillis = 16L)
                app.frame(dtMillis = 32L)
                app.frame(dtMillis = 32L)
                val midNode =
                    assertNotNull(
                        textNode(app.root, "Lens Sheet Content"),
                        "LensSheetPresenter must animate sheet out on router.back()",
                    )
                assertTrue(
                    screenY(midNode) > openY + 10f,
                    "LensSheetPresenter sheet must slide downward on router.back()",
                )
                app.settle()
                assertEquals(LensSheetRoute.Home, router.current)
                assertNull(textNode(app.root, "Lens Sheet Content"))
            }
    }
}
