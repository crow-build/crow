package crow.material3

import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.ui.Box
import crow.ui.Collapsible
import crow.ui.Column
import crow.ui.Modifier
import crow.ui.RoundedCornerShape
import crow.ui.Text
import crow.ui.VerticalScroll
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.height
import crow.ui.node.LNode
import crow.ui.node.TextNode
import crow.ui.padding
import crow.ui.test.headless
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class AppBarSurfaceFabTest {

    private fun collectNodes(root: LNode, predicate: (LNode) -> Boolean): List<LNode> {
        val out = ArrayList<LNode>()
        fun walk(n: LNode) {
            if (predicate(n)) out += n
            for (i in 0 until n.childCount) walk(n.child(i))
        }
        walk(root)
        return out
    }

    private fun findAncestor(node: LNode, predicate: (LNode) -> Boolean): LNode? {
        var cur: LNode? = node
        while (cur != null) {
            if (predicate(cur)) return cur
            cur = cur.parent
        }
        return null
    }

    @Test
    fun mediumTopAppBarCollapsesAndTintsOnScroll() {
        val scheme = lightColorScheme()
        val behavior = Collapsible()

        headless(widthDp = 360, heightDp = 640, density = 1f) {
                MaterialTheme(colorScheme = scheme) {
                    Scaffold(
                        topBar = {
                            MediumTopAppBar(
                                title = { Text("Inbox") },
                                statusBarInsets = false,
                                scrollBehavior = behavior,
                            )
                        }
                    ) { padding ->
                        VerticalScroll(Modifier.fillMaxSize().padding(padding)) {
                            Column(Modifier.fillMaxWidth()) {
                                repeat(30) { i ->
                                    Box(Modifier.fillMaxWidth().height(56.dp)) {
                                        Text("Row $i")
                                    }
                                }
                            }
                        }
                    }
                }
            }
            .use { app ->
                app.settle()
                val bar =
                    collectNodes(app.root) {
                            it.background == scheme.surface && it.measuredHeight == 112
                        }
                        .firstOrNull()
                assertNotNull(
                    bar,
                    "MediumTopAppBar must start at 112 dp expanded height with surface background",
                )
                assertEquals(0f, behavior.collapsedFraction)

                app.drag(fromXDp = 180f, fromYDp = 500f, toXDp = 180f, toYDp = 120f, steps = 12)
                app.settle()
                assertTrue(
                    behavior.collapsedFraction > 0f,
                    "Scrolling down must advance collapsedFraction (got ${behavior.collapsedFraction})",
                )
                assertTrue(behavior.contentUnder, "Scrolled content must mark contentUnder = true")
                assertEquals(
                    scheme.surfaceContainer,
                    bar.background,
                    "Scrolled bar must switch container to surfaceContainer",
                )
            }
    }

    @Test
    fun surfaceComposableProvidesContentColorTonalElevationAndLiveThemeRecolor() {
        val scheme = lightColorScheme()
        val dark = darkColorScheme()

        headless(widthDp = 320, heightDp = 240, density = 1f) {
                MaterialTheme(colorScheme = scheme) {
                    Column(Modifier.padding(16.dp)) {
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            tonalElevation = 4.dp,
                            shadowElevation = 2.dp,
                        ) {
                            Text("Elevated")
                        }
                        Surface(color = MaterialTheme.colorScheme.primaryContainer) {
                            Text("PrimaryBox")
                        }
                    }
                }
            }
            .use { app ->
                app.settle()
                val elevatedText =
                    collectNodes(app.root) { it is TextNode && it.text == "Elevated" }.first()
                        as TextNode
                val elevatedSurface = assertNotNull(elevatedText.parent)
                assertEquals(scheme.surfaceColorAtElevation(4.dp), elevatedSurface.background)
                assertEquals(scheme.onSurface, elevatedText.color)
                assertTrue(
                    elevatedSurface.elevationPx > 0f,
                    "Surface with shadowElevation must set elevationPx",
                )

                val primaryText =
                    collectNodes(app.root) { it is TextNode && it.text == "PrimaryBox" }.first()
                        as TextNode
                val primarySurface = assertNotNull(primaryText.parent)
                assertEquals(scheme.primaryContainer, primarySurface.background)
                assertEquals(scheme.onPrimaryContainer, primaryText.color)

                scheme.applyFrom(dark)
                app.settle()
                assertEquals(dark.surfaceColorAtElevation(4.dp), elevatedSurface.background)
                assertEquals(dark.onSurface, elevatedText.color)
                assertEquals(dark.primaryContainer, primarySurface.background)
                assertEquals(dark.onPrimaryContainer, primaryText.color)
                assertNotEquals(lightColorScheme().primaryContainer, primarySurface.background)
            }
    }

    @Test
    fun extendedFabExpandsCollapsesKeepsA11yLabelAndClicks() {
        var expanded by signal(true)
        var clicks = 0

        headless(widthDp = 320, heightDp = 200, density = 1f) {
                MaterialTheme {
                    Box(Modifier.padding(16.dp)) {
                        ExtendedFloatingActionButton(
                            text = { Text("Compose") },
                            icon = { Text("+") },
                            onClick = { clicks++ },
                            expanded = expanded,
                        )
                    }
                }
            }
            .use { app ->
                app.settle()
                val composeNode =
                    collectNodes(app.root) { it is TextNode && it.text == "Compose" }.first()
                        as TextNode
                val fab = assertNotNull(findAncestor(composeNode) { it.role == LNode.ROLE_BUTTON })
                val expandedWidth = fab.measuredWidth
                assertTrue(
                    expandedWidth > 80,
                    "Expanded FAB should fit icon + label (was $expandedWidth)",
                )

                app.tap("Compose")
                app.settle()
                assertEquals(1, clicks)

                expanded = false
                app.settle()
                val collapsedWidth = fab.measuredWidth
                assertTrue(
                    collapsedWidth < expandedWidth,
                    "Collapsed FAB ($collapsedWidth) must be narrower than expanded ($expandedWidth)",
                )
                // Clipped 0x0 text node remains mounted for TalkBack label.
                val hiddenText =
                    collectNodes(app.root) { it is TextNode && it.text == "Compose" }.firstOrNull()
                assertNotNull(
                    hiddenText,
                    "Collapsed ExtendedFloatingActionButton must keep label mounted for a11y",
                )

                app.tap("+")
                app.settle()
                assertEquals(2, clicks)
            }
    }
}
