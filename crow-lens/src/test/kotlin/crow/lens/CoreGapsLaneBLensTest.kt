package crow.lens

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeProvider
import crow.runtime.TextState
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.ui.AnchorRef
import crow.ui.BalloonState
import crow.ui.Box
import crow.ui.Collapsible
import crow.ui.Column
import crow.ui.Modifier
import crow.ui.PopupSide
import crow.ui.Text
import crow.ui.anchor
import crow.ui.contentDescription
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.height
import crow.ui.node.LNode
import crow.ui.node.TextFieldNode
import crow.ui.node.TextNode
import crow.ui.padding
import crow.ui.size
import crow.ui.test.HeadlessApp
import crow.ui.test.headless
import crow.ui.verticalScroll
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Integration tests for Lane B (`docs/proposal/CORE-GAPS.md` §2) in `crow-lens`. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CoreGapsLaneBLensTest {

    private fun a11yNodes(provider: AccessibilityNodeProvider): List<AccessibilityNodeInfo> {
        val out = ArrayList<AccessibilityNodeInfo>()
        val getChildId =
            AccessibilityNodeInfo::class.java.getMethod("getChildId", Int::class.javaPrimitiveType)
        fun walk(virtualId: Int) {
            val info = provider.createAccessibilityNodeInfo(virtualId) ?: return
            if (virtualId != AccessibilityNodeProvider.HOST_VIEW_ID) out += info
            for (i in 0 until info.childCount) {
                val packed = getChildId.invoke(info, i) as Long
                val childVirtualId = (packed shr 32).toInt()
                if (childVirtualId != AccessibilityNodeProvider.HOST_VIEW_ID) walk(childVirtualId)
            }
        }
        walk(AccessibilityNodeProvider.HOST_VIEW_ID)
        return out
    }

    @Suppress("DEPRECATION")
    private fun screenBoundsOf(info: AccessibilityNodeInfo): Rect =
        Rect().also { info.getBoundsInScreen(it) }

    private fun collectNodes(app: HeadlessApp, predicate: (LNode) -> Boolean): List<LNode> {
        val out = ArrayList<LNode>()
        app.findAll { node ->
            if (predicate(node)) out += node
            false
        }
        return out
    }

    private fun textColorOf(node: LNode): Int {
        val target = if (node is TextFieldNode) node.textNode else node
        val f = TextNode::class.java.getDeclaredField("contentColor")
        f.isAccessible = true
        return f.getInt(target)
    }

    private fun HeadlessApp.pixels(): Bitmap {
        val bitmap = Bitmap.createBitmap(widthPx, heightPx, Bitmap.Config.ARGB_8888)
        host.draw(Canvas(bitmap))
        return bitmap
    }

    @Test
    fun cg07_lensNavigationBarLargeTitle_exposesOnlyOneTitleNode() {
        val behavior = Collapsible()
        headless(widthDp = 360, heightDp = 640, density = 1f) {
                LensTheme {
                    LensScaffold(
                        topBar = {
                            NavigationBar(
                                title = "Settings",
                                largeTitle = true,
                                scrollBehavior = behavior,
                            )
                        }
                    ) { padding ->
                        Column(Modifier.fillMaxSize().verticalScroll().padding(padding)) {
                            repeat(30) { i ->
                                Box(Modifier.fillMaxWidth().height(48.dp)) { Text("Item $i") }
                            }
                        }
                    }
                }
            }
            .use { app ->
                app.settle()
                val provider = checkNotNull(app.host.accessibilityNodeProvider)
                val expandedTitles =
                    a11yNodes(provider).filter { it.text?.toString() == "Settings" }
                assertEquals(
                    1,
                    expandedTitles.size,
                    "Expanded Lens NavigationBar must expose strictly 1 title node",
                )

                app.drag(180f, 450f, 180f, 100f)
                app.settle()
                val collapsedTitles =
                    a11yNodes(provider).filter { it.text?.toString() == "Settings" }
                assertEquals(
                    1,
                    collapsedTitles.size,
                    "Collapsed Lens NavigationBar must expose strictly 1 title node",
                )
            }
    }

    @Test
    fun cg03_lensBalloonNonGlass_recolorsLiveOnThemeSwitch() {
        var dark by signal(false)
        val anchorRef = AnchorRef()
        val balloonState = BalloonState(visible = true)
        headless(widthDp = 240, heightDp = 200, density = 1f) {
                LensTheme(dark = dark) {
                    Box(Modifier.fillMaxSize().padding(top = 120.dp, start = 80.dp)) {
                        Box(Modifier.size(40.dp).anchor(anchorRef))
                        Balloon(
                            state = balloonState,
                            anchor = anchorRef,
                            side = PopupSide.Above,
                            glass = false,
                        ) {
                            Box(Modifier.size(60.dp, 24.dp))
                        }
                    }
                }
            }
            .use { app ->
                app.settle()
                val lightPixel = app.pixels().getPixel(100, 90)

                dark = true
                app.settle()
                val darkPixel = app.pixels().getPixel(100, 90)
                assertNotEquals(
                    lightPixel,
                    darkPixel,
                    "Non-glass Lens Balloon must redraw with dark colors on live theme switch (stayed 0x${lightPixel.toUInt().toString(16)})",
                )
            }
    }

    @Test
    fun cg05_lensGlassChromeAndBalloon_reseedOnHostDarkModeSwitch() {
        val search = TextState("query")
        val balloonState = BalloonState(visible = true)
        val anchorRef = AnchorRef()
        headless(widthDp = 360, heightDp = 320, density = 1f) {
                LensTheme {
                    Box(Modifier.fillMaxSize()) {
                        Column(Modifier.padding(12.dp)) {
                            ToolbarTitle("Title")
                            SearchField(state = search)
                            Box(Modifier.size(40.dp).anchor(anchorRef))
                        }
                        Balloon(
                            state = balloonState,
                            anchor = anchorRef,
                            side = PopupSide.Below,
                            glass = true,
                        ) {
                            Text("Tip text")
                        }
                    }
                }
            }
            .use { app ->
                app.settle()
                // Flip the host configuration to dark mode (simulates Android UI_MODE_NIGHT_YES
                // config change).
                app.setDarkTheme(true)
                app.settle()

                fun isLightInk(argb: Int): Boolean {
                    val r = (argb ushr 16) and 0xFF
                    val g = (argb ushr 8) and 0xFF
                    val b = argb and 0xFF
                    return r > 180 && g > 180 && b > 180
                }

                val titleNode =
                    collectNodes(app) { it is TextNode && it.text.toString() == "Title" }.single()
                val tipNode =
                    collectNodes(app) { it is TextNode && it.text.toString() == "Tip text" }
                        .single()
                val fieldNode = collectNodes(app) { it is TextFieldNode }.single()
                assertTrue(
                    isLightInk(textColorOf(titleNode)),
                    "ToolbarTitle ink must switch to light on host dark mode",
                )
                assertTrue(
                    isLightInk(textColorOf(tipNode)),
                    "Glass Balloon ink must switch to light on host dark mode",
                )
                assertTrue(
                    isLightInk(textColorOf(fieldNode)),
                    "SearchField ink must switch to light on host dark mode",
                )
            }
    }

    @Test
    fun cg04_smallLensControls_have48dpExpandedTouchTargetsAndAcceptOutsideTaps() {
        var smClicks = 0
        var checked by signal(false)
        val search = TextState("hello")
        headless(widthDp = 360, heightDp = 420, density = 1f) {
                LensTheme {
                    Column(Modifier.fillMaxSize().padding(24.dp)) {
                        Box(Modifier.padding(bottom = 24.dp)) {
                            Button(onClick = { smClicks++ }, size = ButtonSize.Sm) {
                                Text("Compact")
                            }
                        }
                        Box(Modifier.padding(bottom = 24.dp)) {
                            Checkbox(
                                checked = checked,
                                onCheckedChange = { checked = it },
                                modifier = Modifier.contentDescription("Lens check"),
                            )
                        }
                        Box(Modifier.padding(bottom = 24.dp)) {
                            SearchField(state = search)
                        }
                    }
                }
            }
            .use { app ->
                app.settle()
                val provider = checkNotNull(app.host.accessibilityNodeProvider)
                val nodes = a11yNodes(provider)

                fun assertMin48(label: String) {
                    val info = nodes.firstOrNull {
                        it.contentDescription?.toString() == label || it.text?.toString() == label
                    }
                    assertNotNull(info, "Expected a11y node for $label")
                    val r = screenBoundsOf(info)
                    assertTrue(
                        r.width() >= 48 && r.height() >= 48,
                        "$label a11y bounds must be >= 48x48dp, got ${r.width()}x${r.height()}",
                    )
                }
                assertMin48("Compact")
                assertMin48("Lens check")
                assertMin48("Clear search")

                // Small Button keeps 32dp visual height, accepts tap 6dp above top edge.
                val smVisual = app.findAll { it.role == LNode.ROLE_BUTTON }.first()
                assertEquals(32f, smVisual.height, 0.5f)
                app.tap(smVisual.centerX, smVisual.top - 6f)
                app.settle()
                assertEquals(
                    1,
                    smClicks,
                    "Tap 6dp above 32dp Button(Sm) (inside 48dp target) must click",
                )

                // Unlabeled Checkbox keeps 36dp visual size, accepts tap 5dp outside right edge.
                val cbVisual = app.find("Lens check")
                assertEquals(36f, cbVisual.width, 0.5f)
                app.tap(cbVisual.right + 5f, cbVisual.centerY)
                app.settle()
                assertTrue(
                    checked,
                    "Tap 5dp outside 36dp Lens Checkbox (inside 48dp target) must toggle",
                )

                // SearchField clear button reverts to compact 28dp height (32dp with 4dp start
                // padding) while accepting tap 8dp above.
                val clearVisual = app.find("Clear search")
                assertEquals(32f, clearVisual.width, 0.5f)
                assertEquals(28f, clearVisual.height, 0.5f)
                app.tap(clearVisual.centerX, clearVisual.top - 8f)
                app.settle()
                assertEquals(
                    "",
                    search.text,
                    "Tap 8dp outside 28dp clear button (inside 48dp target) must clear search",
                )
            }
    }

    @Test
    fun cg02_toaster_attachesTimeoutScaler() {
        val state = ToasterState()
        headless(widthDp = 360, heightDp = 240, density = 1f) {
                LensTheme {
                    Box(Modifier.fillMaxSize()) {
                        Toaster(state)
                    }
                }
            }
            .use { app ->
                app.settle()
                assertNotNull(state.timeoutScaler, "Toaster must wire timeoutScaler()")
            }
    }
}
