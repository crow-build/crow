package crow.material3

import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeProvider
import crow.signals.getValue
import crow.signals.onCleanup
import crow.signals.setValue
import crow.signals.signal
import crow.ui.Box
import crow.ui.Column
import crow.ui.Modifier
import crow.ui.Text
import crow.ui.clickable
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.node.LNode
import crow.ui.padding
import crow.ui.test.headless
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class NavigationSuiteTest {

    // --- NavigationRail ---------------------------------------------------------------------

    @Test
    fun navigationRailIs80DpWideRendersHeaderAndUpdatesSelectedSemantics() {
        var selected by signal(0)
        var headerTaps = 0

        headless(widthDp = 400, heightDp = 600, density = 2f) {
                MaterialTheme {
                    Box(Modifier.fillMaxSize()) {
                        NavigationRail(
                            header = {
                                SmallFloatingActionButton(onClick = { headerTaps++ }) {
                                    Text("+")
                                }
                            },
                            windowInsets = false,
                        ) {
                            NavigationRailItem(
                                selected = selected == 0,
                                onClick = { selected = 0 },
                                icon = { Text("⌂") },
                                label = { Text("Home") },
                            )
                            NavigationRailItem(
                                selected = selected == 1,
                                onClick = { selected = 1 },
                                icon = { Text("⌕") },
                                label = { Text("Search") },
                            )
                            NavigationRailItem(
                                selected = selected == 2,
                                onClick = { selected = 2 },
                                icon = { Text("⚙") },
                                label = { Text("Locked") },
                                enabled = false,
                            )
                        }
                    }
                }
            }
            .use { app ->
                app.settle()

                val railBg = lightColorScheme().surface
                val railNode = app.findAll { it.background == railBg }.first()
                assertEquals(80f, railNode.width, 1f, "NavigationRail must be 80 dp wide")
                assertEquals(600f, railNode.height, 1f, "NavigationRail must fill available height")

                val tabs = app.findAll { it.role == LNode.ROLE_TAB }
                assertEquals(3, tabs.size)
                assertEquals(80f, tabs[0].width, 1f)

                // Header sits above the first rail item and responds to taps.
                val header = app.find("+")
                assertTrue(
                    header.bottom < tabs[0].top,
                    "Header should sit above the first rail item",
                )
                app.tap("+")
                app.settle()
                assertEquals(1, headerTaps)

                // Initial semantics: item 0 selected, never checked; item 2 disabled.
                val initialDump = app.dump()
                val tabLines0 = initialDump.lineSequence().filter { "role=tab" in it }.toList()
                assertEquals(3, tabLines0.size, initialDump)
                assertTrue("role=tab selected" in tabLines0[0], initialDump)
                assertFalse("selected" in tabLines0[1], initialDump)
                assertTrue("disabled" in tabLines0[2], initialDump)
                assertFalse(
                    "checked" in initialDump,
                    "Rail items must report selected, never checked:\n$initialDump",
                )

                // Verify accessibility provider exposes isSelected=true and isCheckable=false.
                val provider = app.host.accessibilityNodeProvider
                val homeInfo =
                    provider
                        .findAccessibilityNodeInfosByText(
                            "Home",
                            AccessibilityNodeProvider.HOST_VIEW_ID,
                        )
                        .orEmpty()
                        .single()
                assertTrue(homeInfo.isSelected)
                assertFalse(homeInfo.isCheckable)

                // Tap Search -> selection moves to item 1 and active indicator pill renders in
                // secondaryContainer.
                app.tap("Search")
                app.settle()
                assertEquals(1, selected)

                val afterDump = app.dump()
                val tabLines1 = afterDump.lineSequence().filter { "role=tab" in it }.toList()
                assertFalse("selected" in tabLines1[0], afterDump)
                assertTrue("role=tab selected" in tabLines1[1], afterDump)

                val indicatorBg = lightColorScheme().secondaryContainer
                val pills = app.findAll { it.background == indicatorBg }
                assertEquals(
                    1,
                    pills.size,
                    "Exactly one active indicator pill should paint secondaryContainer",
                )
                assertEquals(56f, pills[0].width, 1f, "Rail indicator pill should be 56 dp wide")
                assertEquals(32f, pills[0].height, 1f, "Rail indicator pill should be 32 dp tall")

                // Disabled item ignores taps.
                app.tap("Locked")
                app.settle()
                assertEquals(1, selected, "Disabled rail item must ignore taps")
            }
    }

    @Test
    fun navigationRailAlwaysShowLabelFalseAndLiveThemeSwitch() {
        var selected by signal(0)
        val scheme = lightColorScheme()
        var mounts = 0

        headless(widthDp = 400, heightDp = 600, density = 2f) {
                MaterialTheme(colorScheme = scheme) {
                    NavigationRail(windowInsets = false) {
                        mounts++
                        NavigationRailItem(
                            selected = selected == 0,
                            onClick = { selected = 0 },
                            icon = { Text("⌂") },
                            label = { Text("Home") },
                            alwaysShowLabel = false,
                        )
                        NavigationRailItem(
                            selected = selected == 1,
                            onClick = { selected = 1 },
                            icon = { Text("★") },
                            label = { Text("Saved") },
                            alwaysShowLabel = false,
                        )
                    }
                }
            }
            .use { app ->
                app.settle()
                assertEquals(1, mounts)

                // Selected item shows its label; unselected item's label is collapsed to 0×0
                // (merged for a11y).
                assertTrue(app.find("Home").height > 0f)
                val savedBounds = app.find("Saved")
                assertEquals(
                    0f,
                    savedBounds.width,
                    0.5f,
                    "Unselected label with alwaysShowLabel=false should be collapsed",
                )

                // Selecting item 1 reveals Saved and collapses Home.
                app.tap("★")
                app.settle()
                assertEquals(1, selected)
                assertTrue(app.find("Saved").height > 0f)

                // Live theme switch recolors the rail container without remounting.
                assertTrue(app.findAll { it.background == lightColorScheme().surface }.isNotEmpty())
                scheme.applyFrom(darkColorScheme())
                app.frames(2)
                assertEquals(
                    1,
                    mounts,
                    "Theme switch must recolor NavigationRail without remounting",
                )
                assertTrue(app.findAll { it.background == darkColorScheme().surface }.isNotEmpty())
            }
    }

    // --- ModalNavigationDrawer & PermanentNavigationDrawer ----------------------------------

    @Test
    fun modalNavigationDrawerOpenDragToCloseBackEscapeAndOutsideTap() {
        val drawerState = rememberDrawerState(DrawerValue.Closed)
        var selected by signal(0)
        var behindClicks = 0
        val scheme = lightColorScheme()
        var drawerMounts = 0

        headless(widthDp = 400, heightDp = 800, density = 2f) {
                MaterialTheme(colorScheme = scheme) {
                    ModalNavigationDrawer(
                        drawerContent = {
                            drawerMounts++
                            ModalDrawerSheet(windowInsets = false) {
                                Text(
                                    "Mail",
                                    modifier =
                                        Modifier.padding(horizontal = 28.dp, vertical = 12.dp),
                                )
                                NavigationDrawerItem(
                                    label = { Text("Inbox") },
                                    selected = selected == 0,
                                    onClick = { selected = 0 },
                                    modifier =
                                        Modifier.padding(NavigationDrawerItemDefaults.ItemPadding),
                                    icon = { Text("⌂") },
                                    badge = { Text("12") },
                                )
                                NavigationDrawerItem(
                                    label = { Text("Drafts") },
                                    selected = selected == 1,
                                    onClick = { selected = 1 },
                                    modifier =
                                        Modifier.padding(NavigationDrawerItemDefaults.ItemPadding),
                                    icon = { Text("✎") },
                                )
                            }
                        },
                        drawerState = drawerState,
                    ) {
                        Box(Modifier.fillMaxSize().padding(32.dp)) {
                            Text(
                                "Behind Action",
                                modifier = Modifier.padding(16.dp).clickable { behindClicks++ },
                            )
                        }
                    }
                }
            }
            .use { app ->
                app.settle()
                assertTrue(drawerState.isClosed)
                assertNull(app.findOrNull("Inbox"))

                // Behind content is interactive while closed.
                app.tap("Behind Action")
                app.settle()
                assertEquals(1, behindClicks)

                // 1. Open programmatically: sheet appears at left=0, width=360 dp with
                // surfaceContainerLow.
                drawerState.open()
                app.settle()
                assertTrue(drawerState.isOpen)
                assertEquals(1, drawerMounts)
                val sheetBounds =
                    app.findAll { it.background == lightColorScheme().surfaceContainerLow }.first()
                assertEquals(0f, sheetBounds.left, 1f, "Open drawer should rest flush at left=0")
                assertEquals(
                    360f,
                    sheetBounds.width,
                    1f,
                    "ModalDrawerSheet should fill up to 360 dp",
                )
                assertEquals(800f, sheetBounds.height, 1f)

                // Tapping a NavigationDrawerItem updates selected semantics (role=tab, never
                // checked).
                app.tap("Drafts")
                app.settle()
                assertEquals(1, selected)
                val dump = app.dump()
                val tabLines = dump.lineSequence().filter { "role=tab" in it }.toList()
                assertEquals(2, tabLines.size, dump)
                assertFalse("selected" in tabLines[0], dump)
                assertTrue("role=tab selected" in tabLines[1], dump)
                assertFalse(
                    "checked" in dump,
                    "Drawer items must report selected, never checked:\n$dump",
                )

                // Live theme switch recolors open modal drawer without remounting.
                scheme.applyFrom(darkColorScheme())
                app.frames(2)
                assertEquals(1, drawerMounts, "Theme switch must not remount open drawer")
                assertTrue(
                    app.findAll { it.background == darkColorScheme().surfaceContainerLow }
                        .isNotEmpty()
                )
                scheme.applyFrom(lightColorScheme())
                app.frames(2)

                // 2. Dragging left across >50% of the open drawer closes it.
                app.drag(fromXDp = 300f, fromYDp = 400f, toXDp = 40f, toYDp = 400f)
                app.settle()
                assertTrue(
                    drawerState.isClosed,
                    "Dragging open drawer past 50% toward start should close it",
                )
                assertNull(app.findOrNull("Inbox"))

                // 3. Back press closes an open modal drawer.
                drawerState.open()
                app.settle()
                assertTrue(drawerState.isOpen)
                assertTrue(app.back(), "Open ModalNavigationDrawer must consume back")
                app.settle()
                assertTrue(drawerState.isClosed, "Back press must close ModalNavigationDrawer")
                assertNull(app.findOrNull("Inbox"))

                // 4. Escape key closes an open modal drawer.
                drawerState.open()
                app.settle()
                app.key(KeyEvent.KEYCODE_ESCAPE)
                app.settle()
                assertTrue(drawerState.isClosed, "Escape key must close ModalNavigationDrawer")

                // 5. Tapping inside blank area of the drawer does NOT dismiss; tapping scrim
                // outside (x=385) DOES.
                drawerState.open()
                app.settle()
                app.tap(180f, 700f)
                app.settle()
                assertTrue(drawerState.isOpen, "Tapping blank area inside drawer must not dismiss")

                app.tap(385f, 400f)
                app.settle()
                assertTrue(drawerState.isClosed, "Tapping scrim outside drawer must dismiss it")
                assertEquals(
                    1,
                    behindClicks,
                    "Modal drawer scrim must not leak taps to behind content",
                )
            }
    }

    @Test
    fun modalDrawerOpensByDraggingFromStartEdge() {
        val drawerState = rememberDrawerState(DrawerValue.Closed)
        headless(widthDp = 400, heightDp = 800, density = 2f) {
                MaterialTheme {
                    ModalNavigationDrawer(
                        drawerContent = {
                            ModalDrawerSheet(windowInsets = false) {
                                NavigationDrawerItem(
                                    label = { Text("Inbox") },
                                    selected = true,
                                    onClick = {},
                                )
                            }
                        },
                        drawerState = drawerState,
                        gesturesEnabled = true,
                    ) {
                        Box(Modifier.fillMaxSize()) {
                            Text("Content")
                        }
                    }
                }
            }
            .use { app ->
                app.settle()
                assertTrue(drawerState.isClosed)

                // Drag right from the start edge (x = 8 dp -> 300 dp, well past 50% of 360 dp).
                app.drag(fromXDp = 8f, fromYDp = 400f, toXDp = 300f, toYDp = 400f)
                app.settle()

                assertTrue(
                    drawerState.isOpen,
                    "Expected start-edge drag to pull drawer open, got ${drawerState.currentValue}",
                )
                assertNotNull(app.findOrNull("Inbox"))
            }
    }

    @Test
    fun permanentNavigationDrawerLaysOutSideBySideWithContent() {
        var selected by signal(0)
        var contentClicks = 0

        headless(widthDp = 1000, heightDp = 800, density = 1f) {
                MaterialTheme {
                    PermanentNavigationDrawer(
                        drawerContent = {
                            PermanentDrawerSheet(windowInsets = false) {
                                NavigationDrawerItem(
                                    label = { Text("Inbox") },
                                    selected = selected == 0,
                                    onClick = { selected = 0 },
                                    modifier =
                                        Modifier.padding(NavigationDrawerItemDefaults.ItemPadding),
                                )
                                NavigationDrawerItem(
                                    label = { Text("Sent") },
                                    selected = selected == 1,
                                    onClick = { selected = 1 },
                                    modifier =
                                        Modifier.padding(NavigationDrawerItemDefaults.ItemPadding),
                                )
                            }
                        }
                    ) {
                        Box(Modifier.fillMaxSize().padding(24.dp)) {
                            Text(
                                "Body Action",
                                modifier = Modifier.padding(16.dp).clickable { contentClicks++ },
                            )
                        }
                    }
                }
            }
            .use { app ->
                app.settle()
                val sheetBounds =
                    app.findAll { it.background == lightColorScheme().surface }.first()
                assertEquals(0f, sheetBounds.left, 1f)
                assertEquals(360f, sheetBounds.width, 1f)
                assertEquals(800f, sheetBounds.height, 1f)

                val body = app.find("Body Action")
                assertTrue(
                    body.left >= 360f,
                    "Content should start to the right of the 360 dp permanent drawer, got ${body.left}",
                )

                app.tap("Sent")
                app.tap("Body Action")
                app.settle()
                assertEquals(1, selected)
                assertEquals(1, contentClicks)
            }
    }

    // --- NavigationSuiteScaffold ------------------------------------------------------------

    @Test
    fun windowWidthSizeClassAndLayoutTypeFollowM3Breakpoints() {
        assertEquals(WindowWidthSizeClass.Compact, WindowWidthSizeClass.fromWidth(400.dp))
        assertEquals(WindowWidthSizeClass.Compact, WindowWidthSizeClass.fromWidth(599.dp))
        assertEquals(WindowWidthSizeClass.Medium, WindowWidthSizeClass.fromWidth(600.dp))
        assertEquals(WindowWidthSizeClass.Medium, WindowWidthSizeClass.fromWidth(700.dp))
        assertEquals(WindowWidthSizeClass.Medium, WindowWidthSizeClass.fromWidth(839.dp))
        assertEquals(WindowWidthSizeClass.Expanded, WindowWidthSizeClass.fromWidth(840.dp))
        assertEquals(WindowWidthSizeClass.Expanded, WindowWidthSizeClass.fromWidth(1000.dp))

        assertEquals(
            NavigationSuiteType.NavigationBar,
            NavigationSuiteScaffoldDefaults.calculateLayoutType(400.dp),
        )
        assertEquals(
            NavigationSuiteType.NavigationRail,
            NavigationSuiteScaffoldDefaults.calculateLayoutType(700.dp),
        )
        assertEquals(
            NavigationSuiteType.NavigationDrawer,
            NavigationSuiteScaffoldDefaults.calculateLayoutType(1000.dp),
        )
    }

    @Test
    fun navigationSuiteScaffoldRendersBarAt400DpRailAt700DpAndDrawerAt1000Dp() {
        // 1. Compact (400 dp) -> bottom NavigationBar.
        run {
            var current by signal(0)
            headless(widthDp = 400, heightDp = 800, density = 1f) {
                    MaterialTheme {
                        NavigationSuiteScaffold(
                            navigationSuiteItems = {
                                item(
                                    selected = current == 0,
                                    onClick = { current = 0 },
                                    icon = { Text("⌂") },
                                    label = { Text("Home") },
                                )
                                item(
                                    selected = current == 1,
                                    onClick = { current = 1 },
                                    icon = { Text("★") },
                                    label = { Text("Saved") },
                                )
                            },
                            layoutType =
                                NavigationSuiteScaffoldDefaults.calculateLayoutType(400.dp),
                            windowInsets = false,
                        ) {
                            Box(Modifier.fillMaxSize().padding(16.dp)) { Text("Screen Body") }
                        }
                    }
                }
                .use { app ->
                    app.settle()
                    val tabs = app.findAll { it.role == LNode.ROLE_TAB }
                    assertEquals(2, tabs.size)
                    // NavigationBar items sit horizontally at the bottom (top == 720, height ==
                    // 80).
                    assertEquals(
                        720f,
                        tabs[0].top,
                        1f,
                        "Compact suite should place NavigationBar at bottom",
                    )
                    assertEquals(80f, tabs[0].height, 1f)
                    assertEquals(tabs[0].top, tabs[1].top, 1f, "Bar items should sit side-by-side")
                    assertTrue(tabs[1].left > tabs[0].left)

                    app.tap("Saved")
                    app.settle()
                    assertEquals(1, current)
                }
        }

        // 2. Medium (700 dp) -> 80 dp side NavigationRail.
        run {
            var current by signal(0)
            headless(widthDp = 700, heightDp = 800, density = 1f) {
                    MaterialTheme {
                        NavigationSuiteScaffold(
                            navigationSuiteItems = {
                                item(
                                    selected = current == 0,
                                    onClick = { current = 0 },
                                    icon = { Text("⌂") },
                                    label = { Text("Home") },
                                )
                                item(
                                    selected = current == 1,
                                    onClick = { current = 1 },
                                    icon = { Text("★") },
                                    label = { Text("Saved") },
                                )
                            },
                            layoutType =
                                NavigationSuiteScaffoldDefaults.calculateLayoutType(700.dp),
                            windowInsets = false,
                        ) {
                            Box(Modifier.fillMaxSize().padding(16.dp)) { Text("Screen Body") }
                        }
                    }
                }
                .use { app ->
                    app.settle()
                    val tabs = app.findAll { it.role == LNode.ROLE_TAB }
                    assertEquals(2, tabs.size)
                    assertEquals(0f, tabs[0].left, 1f)
                    assertEquals(
                        80f,
                        tabs[0].width,
                        1f,
                        "Medium suite should place 80 dp NavigationRail on start",
                    )
                    assertTrue(tabs[1].top > tabs[0].top, "Rail items should stack vertically")
                    val body = app.find("Screen Body")
                    assertTrue(
                        body.left >= 80f,
                        "Content should sit to the right of the 80 dp rail, got ${body.left}",
                    )

                    app.tap("Saved")
                    app.settle()
                    assertEquals(1, current)
                }
        }

        // 3. Expanded (1000 dp) -> 360 dp permanent NavigationDrawer.
        run {
            var current by signal(0)
            headless(widthDp = 1000, heightDp = 800, density = 1f) {
                    MaterialTheme {
                        NavigationSuiteScaffold(
                            navigationSuiteItems = {
                                item(
                                    selected = current == 0,
                                    onClick = { current = 0 },
                                    icon = { Text("⌂") },
                                    label = { Text("Home") },
                                )
                                item(
                                    selected = current == 1,
                                    onClick = { current = 1 },
                                    icon = { Text("★") },
                                    label = { Text("Saved") },
                                )
                            },
                            layoutType =
                                NavigationSuiteScaffoldDefaults.calculateLayoutType(1000.dp),
                            windowInsets = false,
                        ) {
                            Box(Modifier.fillMaxSize().padding(16.dp)) { Text("Screen Body") }
                        }
                    }
                }
                .use { app ->
                    app.settle()
                    val tabs = app.findAll { it.role == LNode.ROLE_TAB }
                    assertEquals(2, tabs.size)
                    assertEquals(
                        56f,
                        tabs[0].height,
                        1f,
                        "Expanded suite should render 56 dp NavigationDrawerItems",
                    )
                    assertTrue(
                        tabs[0].width > 300f,
                        "Drawer item should span the 360 dp drawer (minus 24 dp horizontal padding), got ${tabs[0].width}",
                    )
                    val body = app.find("Screen Body")
                    assertTrue(
                        body.left >= 360f,
                        "Content should sit to the right of the 360 dp drawer, got ${body.left}",
                    )

                    app.tap("Saved")
                    app.settle()
                    assertEquals(1, current)
                }
        }
    }

    @Test
    fun navigationSuiteScaffoldSwitchesChromeLiveWithoutRemountingContent() {
        var layoutType by signal(NavigationSuiteType.NavigationBar)
        var current by signal(0)
        var contentMounts = 0
        var contentUnmounts = 0

        headless(widthDp = 1000, heightDp = 800, density = 1f) {
                MaterialTheme {
                    NavigationSuiteScaffold(
                        navigationSuiteItems = {
                            item(
                                selected = current == 0,
                                onClick = { current = 0 },
                                icon = { Text("⌂") },
                                label = { Text("Home") },
                            )
                            item(
                                selected = current == 1,
                                onClick = { current = 1 },
                                icon = { Text("★") },
                                label = { Text("Saved") },
                            )
                        },
                        layoutType = layoutType,
                        windowInsets = false,
                    ) {
                        contentMounts++
                        onCleanup { contentUnmounts++ }
                        var localCount by signal(0)
                        Column(Modifier.padding(16.dp)) {
                            Text(
                                "Count: $localCount",
                                modifier = Modifier.padding(8.dp).clickable { localCount++ },
                            )
                        }
                    }
                }
            }
            .use { app ->
                app.settle()
                assertEquals(1, contentMounts)
                app.tap("Count: 0")
                app.settle()
                assertNotNull(app.findOrNull("Count: 1"))

                // Switch live: Bar -> Rail -> Drawer -> None -> Bar.
                layoutType = NavigationSuiteType.NavigationRail
                app.settle()
                assertEquals(
                    1,
                    contentMounts,
                    "Switching to NavigationRail must not remount content",
                )
                assertEquals(0, contentUnmounts)
                assertNotNull(
                    app.findOrNull("Count: 1"),
                    "Content local state must survive Bar -> Rail switch",
                )
                assertEquals(80f, app.findAll { it.role == LNode.ROLE_TAB }.first().width, 1f)

                layoutType = NavigationSuiteType.NavigationDrawer
                app.settle()
                assertEquals(
                    1,
                    contentMounts,
                    "Switching to NavigationDrawer must not remount content",
                )
                assertEquals(0, contentUnmounts)
                assertNotNull(
                    app.findOrNull("Count: 1"),
                    "Content local state must survive Rail -> Drawer switch",
                )
                assertTrue(app.findAll { it.role == LNode.ROLE_TAB }.first().width > 300f)

                layoutType = NavigationSuiteType.None
                app.settle()
                assertEquals(1, contentMounts)
                assertEquals(0, app.findAll { it.role == LNode.ROLE_TAB }.size)
                assertNotNull(app.findOrNull("Count: 1"))

                layoutType = NavigationSuiteType.NavigationBar
                app.settle()
                assertEquals(1, contentMounts)
                assertEquals(720f, app.findAll { it.role == LNode.ROLE_TAB }.first().top, 1f)
            }
    }

    @Test
    fun modalNavigationDrawerConfirmStateChangeVetoBlocksDismissalAndInitialOpenWorks() {
        var allowClose = false
        val drawerState =
            rememberDrawerState(
                initialValue = DrawerValue.Open,
                confirmStateChange = { target -> target != DrawerValue.Closed || allowClose },
            )

        headless(widthDp = 400, heightDp = 800, density = 2f) {
                MaterialTheme {
                    ModalNavigationDrawer(
                        drawerContent = {
                            ModalDrawerSheet(windowInsets = false) {
                                NavigationDrawerItem(
                                    label = { Text("Locked Drawer") },
                                    selected = true,
                                    onClick = {},
                                    modifier =
                                        Modifier.padding(NavigationDrawerItemDefaults.ItemPadding),
                                )
                            }
                        },
                        drawerState = drawerState,
                    ) {
                        Box(Modifier.fillMaxSize()) { Text("Behind") }
                    }
                }
            }
            .use { app ->
                app.settle()
                assertTrue(drawerState.isOpen, "Drawer starting Open must be open on first settle")
                assertNotNull(app.findOrNull("Locked Drawer"))

                // Back press, scrim tap, and drag-to-close are all vetoed while allowClose ==
                // false.
                assertTrue(app.back(), "Modal drawer still consumes back when close is vetoed")
                app.settle()
                assertTrue(drawerState.isOpen, "Vetoed back press must keep drawer open")

                app.tap(385f, 400f)
                app.settle()
                assertTrue(drawerState.isOpen, "Vetoed scrim tap must keep drawer open")

                app.drag(fromXDp = 300f, fromYDp = 400f, toXDp = 40f, toYDp = 400f)
                app.settle()
                assertTrue(drawerState.isOpen, "Vetoed drag-to-close must spring drawer back open")

                // Once veto lifts, back closes it cleanly.
                allowClose = true
                app.back()
                app.settle()
                assertTrue(drawerState.isClosed)
                assertNull(app.findOrNull("Locked Drawer"))

                // snapTo(Open) and snapTo(Closed) jump immediately.
                drawerState.snapTo(DrawerValue.Open)
                app.settle()
                assertTrue(drawerState.isOpen)
                drawerState.snapTo(DrawerValue.Closed)
                app.settle()
                assertTrue(drawerState.isClosed)
            }
    }

    @Test
    fun navigationSuiteScaffoldRendersBadgesAcrossBarRailAndDrawer() {
        var layoutType by signal(NavigationSuiteType.NavigationBar)
        headless(widthDp = 1000, heightDp = 800, density = 1f) {
                MaterialTheme {
                    NavigationSuiteScaffold(
                        navigationSuiteItems = {
                            item(
                                selected = true,
                                onClick = {},
                                icon = { Text("⌂") },
                                label = { Text("Inbox") },
                                badge = { Badge { Text("9") } },
                            )
                        },
                        layoutType = layoutType,
                        windowInsets = false,
                    ) {
                        Box(Modifier.fillMaxSize()) { Text("Body") }
                    }
                }
            }
            .use { app ->
                app.settle()
                assertNotNull(app.findOrNull("9"), "Badge should render in NavigationBar")

                layoutType = NavigationSuiteType.NavigationRail
                app.settle()
                assertNotNull(app.findOrNull("9"), "Badge should render in NavigationRail")

                layoutType = NavigationSuiteType.NavigationDrawer
                app.settle()
                assertNotNull(app.findOrNull("9"), "Badge should render in NavigationDrawer")
            }
    }

    @Test
    fun navigationSuiteScaffoldSwitchesLiveFromWindowSizeResizeWithoutRemountingContent() {
        var contentMounts = 0
        var contentUnmounts = 0
        var selected by signal(0)

        headless(widthDp = 400, heightDp = 800, density = 1f) {
                MaterialTheme {
                    NavigationSuiteScaffold(
                        navigationSuiteItems = {
                            item(
                                selected = selected == 0,
                                onClick = { selected = 0 },
                                icon = { Text("⌂") },
                                label = { Text("Home") },
                            )
                            item(
                                selected = selected == 1,
                                onClick = { selected = 1 },
                                icon = { Text("★") },
                                label = { Text("Saved") },
                            )
                        },
                        windowInsets = false,
                    ) {
                        contentMounts++
                        crow.signals.onCleanup { contentUnmounts++ }
                        Box(Modifier.fillMaxSize()) { Text("Adaptive Body") }
                    }
                }
            }
            .use { app ->
                app.settle()
                // Compact (400 dp): bottom NavigationBar (Home near bottom edge).
                val homeCompact = app.find("Home")
                assertTrue(
                    homeCompact.top > 700f,
                    "Expected bottom NavigationBar at 400 dp, got top=${homeCompact.top}",
                )

                // Resize live to Medium (700 dp): side 80 dp NavigationRail (Home near top-left).
                app.resize(widthDp = 700, heightDp = 800)
                app.settle()
                val homeMedium = app.find("Home")
                assertTrue(
                    homeMedium.top < 200f && homeMedium.right <= 85f,
                    "Expected NavigationRail at 700 dp, got $homeMedium",
                )

                // Resize live to Expanded (1000 dp): side PermanentDrawerSheet (width > 120 dp,
                // top-left).
                app.resize(widthDp = 1000, heightDp = 800)
                app.settle()
                val bodyExpanded = app.find("Adaptive Body")
                assertTrue(
                    bodyExpanded.left >= 240f,
                    "Expected PermanentDrawerSheet beside body at 1000 dp, got body.left=${bodyExpanded.left}",
                )

                assertEquals(1, contentMounts, "Content must not remount on live window resize")
                assertEquals(0, contentUnmounts, "Content must stay mounted across window resize")
            }
    }
}
