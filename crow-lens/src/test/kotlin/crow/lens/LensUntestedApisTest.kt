package crow.lens

import android.view.accessibility.AccessibilityNodeProvider
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.symbols.Symbols
import crow.symbols.rounded.Delete
import crow.symbols.rounded.Home
import crow.symbols.rounded.Search
import crow.symbols.rounded.Share
import crow.symbols.rounded.Star
import crow.ui.AnchorRef
import crow.ui.BalloonState
import crow.ui.Box
import crow.ui.Column
import crow.ui.Modifier
import crow.ui.PopupSide
import crow.ui.SheetDetent
import crow.ui.SheetState
import crow.ui.SpatialNavTransition
import crow.ui.Text
import crow.ui.anchor
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.height
import crow.ui.node.LNode
import crow.ui.node.TextNode
import crow.ui.padding
import crow.ui.size
import crow.ui.test.headless
import crow.ui.verticalScroll
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class LensUntestedApisTest {

    private fun collectNodes(root: LNode, pred: (LNode) -> Boolean): List<LNode> {
        val out = ArrayList<LNode>()
        fun walk(n: LNode) {
            if (pred(n)) out += n
            for (i in 0 until n.childCount) walk(n.child(i))
        }
        walk(root)
        return out
    }

    private fun textNode(root: LNode, text: String): TextNode =
        collectNodes(root) { it is TextNode && it.text == text }.first() as TextNode

    @Test
    fun toolbarToolbarButtonAndToolbarTitleLayoutClickDisabledAndThemeRecolor() {
        var dark by signal(false)
        var enabled by signal(true)
        var title by signal("Draft")
        var taps = 0
        lateinit var colors: LensColors

        headless(widthDp = 360, heightDp = 120, density = 1f) {
                LensTheme(dark = dark) {
                    colors = Lens.colors
                    Toolbar(Modifier.padding(16.dp)) {
                        ToolbarButton(onClick = { taps++ }, enabled = enabled) { Text("Plus") }
                        ToolbarTitle(title)
                    }
                }
            }
            .use { app ->
                app.settle()
                val btnBounds = app.find("Plus")
                val titleBounds = app.find("Draft")
                assertTrue(
                    titleBounds.left > btnBounds.right,
                    "Toolbar lays out items horizontally",
                )

                app.tap("Plus")
                app.settle()
                assertEquals(1, taps)

                val lightTitleColor = textNode(app.root, "Draft").color
                dark = true
                title = "Saved"
                enabled = false
                app.settle()
                assertNotNull(app.findOrNull("Saved"))
                val darkTitleColor = textNode(app.root, "Saved").color
                assertTrue(
                    darkTitleColor != lightTitleColor,
                    "ToolbarTitle ink must recolor live on dark switch",
                )
                assertEquals(colors.label, darkTitleColor)

                app.tap("Plus")
                app.settle()
                assertEquals(1, taps, "Disabled ToolbarButton must not fire onClick")
            }
    }

    @Test
    fun iconTileCardCardTitleCardDescriptionAndBadgeLayoutAndLiveRecolor() {
        var dark by signal(false)
        var accent by signal(LensColors.Blue)
        lateinit var colors: LensColors

        headless(widthDp = 360, heightDp = 420, density = 1f) {
                LensTheme(dark = dark, accent = accent) {
                    colors = Lens.colors
                    Column(Modifier.fillMaxWidth().padding(16.dp)) {
                        Card {
                            CardTitle("Storage")
                            CardDescription("12 GB used")
                            IconTile(Symbols.Rounded.Star, 0xFF2563EB.toInt())
                            Badge("New", variant = BadgeVariant.Default)
                            Badge("Beta", variant = BadgeVariant.Secondary)
                            Badge("v2", variant = BadgeVariant.Outline)
                            Badge("Alert", variant = BadgeVariant.Destructive)
                        }
                    }
                }
            }
            .use { app ->
                app.settle()
                val titleBounds = app.find("Storage")
                val descBounds = app.find("12 GB used")
                assertTrue(
                    descBounds.top >= titleBounds.bottom,
                    "CardDescription sits below CardTitle",
                )

                val tileNode =
                    collectNodes(app.root) {
                            it.measuredWidth == 30 &&
                                it.measuredHeight == 30 &&
                                it.background == 0xFF2563EB.toInt()
                        }
                        .singleOrNull()
                assertNotNull(tileNode, "IconTile must measure 30x30 dp with given background")

                val lightCardBg = colors.card
                val cardNode =
                    collectNodes(app.root) {
                            it.background == lightCardBg && it.borderColor == colors.border
                        }
                        .first()
                assertEquals(colors.label, textNode(app.root, "Storage").color)
                assertEquals(colors.secondaryLabel, textNode(app.root, "12 GB used").color)
                assertEquals(colors.onAccent, textNode(app.root, "New").color)
                assertEquals(0xFFFFFFFF.toInt(), textNode(app.root, "Alert").color)

                // Live theme + accent switch updates card surface, border, description, and default
                // badge.
                dark = true
                accent = LensColors.Mint
                app.settle()
                assertEquals(colors.card, cardNode.background, "Card surface must recolor live")
                assertEquals(colors.border, cardNode.borderColor, "Card border must recolor live")
                assertEquals(colors.secondaryLabel, textNode(app.root, "12 GB used").color)
                assertEquals(colors.onAccent, textNode(app.root, "New").color)
                val outlineBadge =
                    collectNodes(app.root) {
                            it.borderColor == colors.separator && it.measuredHeight in 16..32
                        }
                        .firstOrNull()
                assertNotNull(outlineBadge, "Outline Badge must recolor border live")
            }
    }

    @Test
    fun lensScaffoldAndNavigationBarLayoutCollapseAndHideDuplicateTitle() {
        var dark by signal(false)
        var navTaps = 0
        var tab by signal(0)
        lateinit var colors: LensColors

        headless(widthDp = 360, heightDp = 640, density = 1f) {
                LensTheme(dark = dark) {
                    colors = Lens.colors
                    LensScaffold(
                        topBar = {
                            NavigationBar(
                                title = "Library",
                                largeTitle = true,
                                trailing = {
                                    ToolbarButton(onClick = { navTaps++ }) { Text("+") }
                                },
                            )
                        },
                        bottomBar = {
                            TabBar(
                                items =
                                    listOf(
                                        TabItem("Home", Symbols.Rounded.Home),
                                        TabItem("Search", Symbols.Rounded.Search),
                                    ),
                                selected = tab,
                                onSelect = { tab = it },
                            )
                        },
                    ) { padding ->
                        Column(Modifier.fillMaxSize().verticalScroll().padding(padding)) {
                            for (i in 0 until 30) {
                                Box(Modifier.fillMaxWidth().height(48.dp)) { Text("Row $i") }
                            }
                        }
                    }
                }
            }
            .use { app ->
                app.settle()
                val scaffoldRoot =
                    collectNodes(app.root) { it.background == colors.groupedBackground }.first()
                assertEquals(colors.groupedBackground, scaffoldRoot.background)

                // Trailing toolbar button inside NavigationBar works.
                app.tap("+")
                app.settle()
                assertEquals(1, navTaps)

                // Initially expanded: large title is visible, small title is faded out; TalkBack
                // hears "Library" exactly once.
                val titleNodes = collectNodes(app.root) { it is TextNode && it.text == "Library" }
                assertEquals(2, titleNodes.size, "NavigationBar mounts small and large title")
                fun a11yLibraryCount(): Int {
                    val provider: AccessibilityNodeProvider =
                        checkNotNull(app.host.accessibilityNodeProvider)
                    var count = 0
                    for (id in 0..256) {
                        val info = provider.createAccessibilityNodeInfo(id) ?: continue
                        if (info.text?.toString() == "Library") count++
                    }
                    return count
                }
                assertEquals(
                    1,
                    a11yLibraryCount(),
                    "Expanded NavigationBar must expose Library to TalkBack only once",
                )
                assertEquals(
                    0f,
                    titleNodes[0].layerProperties()[0],
                    0.01f,
                    "Small title alpha should be 0 when expanded",
                )

                // Scroll content up to collapse NavigationBar.
                app.drag(180f, 450f, 180f, 80f)
                app.settle()
                assertEquals(
                    1,
                    a11yLibraryCount(),
                    "Collapsed NavigationBar must still expose Library to TalkBack only once",
                )
                assertTrue(
                    titleNodes[0].layerProperties()[0] > 0.5f,
                    "Small title should fade in after scroll collapse",
                )

                // Live dark mode recolors scaffold background.
                dark = true
                app.settle()
                assertEquals(colors.groupedBackground, scaffoldRoot.background)
            }
    }

    @Test
    fun sheetOpensWithGrabberRecolorsLiveAndDismissesOnBack() {
        var dark by signal(false)
        val sheetState = SheetState(detents = listOf(SheetDetent.Medium, SheetDetent.Large))
        var dismissCalls = 0
        lateinit var colors: LensColors

        headless(widthDp = 360, heightDp = 640, density = 1f) {
                LensTheme(dark = dark) {
                    colors = Lens.colors
                    Box(Modifier.fillMaxSize()) {
                        Text("Behind sheet")
                        Sheet(
                            state = sheetState,
                            onDismissRequest = {
                                dismissCalls++
                                sheetState.hide()
                            },
                            showGrabber = true,
                        ) {
                            Column(Modifier.padding(16.dp)) {
                                Text("Sheet Body")
                            }
                        }
                    }
                }
            }
            .use { app ->
                app.settle()
                sheetState.show(SheetDetent.Medium)
                app.settle()
                assertNotNull(app.findOrNull("Sheet Body"))
                val grabber =
                    collectNodes(app.root) { it.measuredWidth == 36 && it.measuredHeight == 5 }
                        .singleOrNull()
                assertNotNull(grabber, "Sheet grabber pill must render 36x5 dp")
                assertEquals(colors.tertiaryLabel, grabber.background)

                dark = true
                app.settle()
                assertEquals(
                    colors.tertiaryLabel,
                    grabber.background,
                    "Sheet grabber must recolor live",
                )

                app.back()
                app.settle()
                assertEquals(1, dismissCalls, "Back must invoke Sheet onDismissRequest")
                assertFalse(sheetState.isVisible, "Sheet must close after dismiss")
            }
    }

    @Test
    fun menuMenuItemAndMenuDividerDismissOnBackAndRecolorLive() {
        val anchorRef = AnchorRef()
        var dark by signal(false)
        var open by signal(true)
        var dismissCalls = 0
        var shareClicks = 0
        lateinit var colors: LensColors

        headless(widthDp = 360, heightDp = 640, density = 1f) {
                LensTheme(dark = dark) {
                    colors = Lens.colors
                    Box(Modifier.fillMaxSize().padding(16.dp)) {
                        Box(Modifier.size(40.dp).anchor(anchorRef))
                        Menu(
                            open = open,
                            anchor = anchorRef,
                            onDismissRequest = {
                                dismissCalls++
                                open = false
                            },
                        ) {
                            MenuItem(
                                "Share",
                                onClick = { shareClicks++ },
                                icon = Symbols.Rounded.Share,
                            )
                            MenuDivider()
                            MenuItem(
                                "Delete",
                                onClick = {},
                                icon = Symbols.Rounded.Delete,
                                destructive = true,
                                enabled = false,
                            )
                        }
                    }
                }
            }
            .use { app ->
                app.settle()
                val divider =
                    collectNodes(app.root) {
                            it.background == colors.separator && it.measuredWidth > 0
                        }
                        .firstOrNull()
                assertNotNull(divider, "MenuDivider must render separator hairline")

                app.tap("Share")
                app.settle()
                assertEquals(1, shareClicks)

                dark = true
                app.settle()
                assertEquals(colors.separator, divider.background, "MenuDivider must recolor live")

                app.back()
                app.settle()
                assertEquals(1, dismissCalls, "Back must dismiss Menu")
                assertNull(app.findOrNull("Share"))
            }
    }

    @Test
    fun alertDialogConfirmsDismissesAndRecolorsLive() {
        var dark by signal(false)
        var open by signal(true)
        var confirmed = 0
        var dismissed = 0
        lateinit var colors: LensColors

        headless(widthDp = 360, heightDp = 640, density = 1f) {
                LensTheme(dark = dark) {
                    colors = Lens.colors
                    Box(Modifier.fillMaxSize()) {
                        AlertDialog(
                            open = open,
                            onDismissRequest = {
                                dismissed++
                                open = false
                            },
                            title = "Delete draft?",
                            message = "This cannot be undone.",
                            confirm = "Delete",
                            onConfirm = {
                                confirmed++
                                open = false
                            },
                            dismiss = "Cancel",
                            destructive = true,
                        )
                    }
                }
            }
            .use { app ->
                app.settle()
                assertNotNull(app.findOrNull("Delete draft?"))
                assertNotNull(app.findOrNull("This cannot be undone."))
                assertEquals(
                    colors.secondaryLabel,
                    textNode(app.root, "This cannot be undone.").color,
                )

                dark = true
                app.settle()
                assertEquals(
                    colors.secondaryLabel,
                    textNode(app.root, "This cannot be undone.").color,
                    "AlertDialog message must recolor live",
                )

                app.tap("Delete")
                app.settle()
                assertEquals(1, confirmed)
                assertNull(app.findOrNull("Delete draft?"))

                open = true
                app.settle()
                app.tap("Cancel")
                app.settle()
                assertEquals(1, dismissed)
                assertNull(app.findOrNull("Delete draft?"))

                open = true
                app.settle()
                app.back()
                app.settle()
                assertEquals(2, dismissed, "Back must dismiss AlertDialog")
            }
    }

    @Test
    fun balloonShowsGlassAndSolidModesRecolorsLiveAndDismisses() {
        var dark by signal(false)
        val anchorRef = AnchorRef()
        val solidState = BalloonState()
        val glassState = BalloonState()
        lateinit var colors: LensColors

        headless(widthDp = 360, heightDp = 640, density = 1f) {
                LensTheme(dark = dark) {
                    colors = Lens.colors
                    Box(Modifier.fillMaxSize().padding(top = 200.dp, start = 140.dp)) {
                        Box(Modifier.size(48.dp).anchor(anchorRef))
                        Balloon(
                            state = solidState,
                            anchor = anchorRef,
                            side = PopupSide.Above,
                            glass = false,
                        ) {
                            Text("Solid tip")
                        }
                        Balloon(
                            state = glassState,
                            anchor = anchorRef,
                            side = PopupSide.Below,
                            glass = true,
                        ) {
                            Text("Glass tip")
                        }
                    }
                }
            }
            .use { app ->
                app.settle()
                solidState.show()
                app.settle()
                assertNotNull(app.findOrNull("Solid tip"))
                assertEquals(colors.label, textNode(app.root, "Solid tip").color)

                dark = true
                app.settle()
                assertEquals(
                    colors.label,
                    textNode(app.root, "Solid tip").color,
                    "Solid Balloon text must recolor live",
                )

                solidState.dismiss()
                app.settle()
                assertNull(app.findOrNull("Solid tip"))

                glassState.show()
                app.settle()
                assertNotNull(app.findOrNull("Glass tip"))
                glassState.dismiss()
                app.settle()
                assertNull(app.findOrNull("Glass tip"))
            }
    }

    @Test
    fun lensTransitionsAndConcentricRadiusBehaveAsSpecified() {
        val slide: SpatialNavTransition = LensTransitions.slide()
        val stack: SpatialNavTransition = LensTransitions.cardStack(visibleDepth = 2)
        val zoom: SpatialNavTransition = LensTransitions.depthZoom()
        assertNotNull(slide)
        assertNotNull(stack)
        assertNotNull(zoom)
        assertTrue(slide !== stack && stack !== zoom && slide !== zoom)

        assertEquals(10.dp, LensRadius.concentric(16.dp, 6.dp))
        assertEquals(0.dp, LensRadius.concentric(8.dp, 8.dp))
        assertEquals(
            0.dp,
            LensRadius.concentric(8.dp, 20.dp),
            "concentric radius must clamp at 0 dp",
        )
    }
}
