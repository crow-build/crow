package crow.material3

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeProvider
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.style.Interaction
import crow.ui.AnchorRef
import crow.ui.Box
import crow.ui.Collapsible
import crow.ui.Column
import crow.ui.FocusRequester
import crow.ui.Modifier
import crow.ui.Text
import crow.ui.anchor
import crow.ui.background
import crow.ui.contentDescription
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.focusRequester
import crow.ui.height
import crow.ui.indication
import crow.ui.interaction
import crow.ui.padding
import crow.ui.size
import crow.ui.test.HeadlessApp
import crow.ui.test.headless
import crow.ui.verticalScroll
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Integration tests for Lane B (`docs/proposal/CORE-GAPS.md` §2) in `crow-material3`. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CoreGapsLaneBMaterial3Test {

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

    private fun HeadlessApp.pixels(): Bitmap {
        val bitmap = Bitmap.createBitmap(widthPx, heightPx, Bitmap.Config.ARGB_8888)
        host.draw(Canvas(bitmap))
        return bitmap
    }

    @Test
    fun cg07_collapsingMediumAndLargeTopAppBars_exposeOnlyOneTitleNode() {
        for (large in listOf(false, true)) {
            val behavior = Collapsible()
            headless(widthDp = 360, heightDp = 640, density = 1f) {
                    MaterialTheme {
                        Scaffold(
                            topBar = {
                                if (large) {
                                    LargeTopAppBar(
                                        title = { Text("Inbox") },
                                        statusBarInsets = false,
                                        scrollBehavior = behavior,
                                    )
                                } else {
                                    MediumTopAppBar(
                                        title = { Text("Inbox") },
                                        statusBarInsets = false,
                                        scrollBehavior = behavior,
                                    )
                                }
                            }
                        ) { padding ->
                            Column(Modifier.fillMaxSize().verticalScroll().padding(padding)) {
                                repeat(30) { i ->
                                    Box(Modifier.fillMaxWidth().height(48.dp)) { Text("Row $i") }
                                }
                            }
                        }
                    }
                }
                .use { app ->
                    app.settle()
                    val provider = checkNotNull(app.host.accessibilityNodeProvider)
                    val label = if (large) "LargeTopAppBar" else "MediumTopAppBar"
                    val expandedTitles =
                        a11yNodes(provider).filter { it.text?.toString() == "Inbox" }
                    assertEquals(
                        1,
                        expandedTitles.size,
                        "Expanded $label must expose strictly 1 title node to TalkBack",
                    )

                    app.drag(180f, 450f, 180f, 100f)
                    app.settle()
                    val collapsedTitles =
                        a11yNodes(provider).filter { it.text?.toString() == "Inbox" }
                    assertEquals(
                        1,
                        collapsedTitles.size,
                        "Collapsed $label must expose strictly 1 title node to TalkBack",
                    )
                }
        }
    }

    @Test
    fun cg08_dropdownMenuItemDisabled_isUnfocusableAndDisabled_andFlipsBackLive() {
        var enabled by signal(false)
        val anchorRef = AnchorRef()
        val focusReq = FocusRequester()
        var clicked = 0
        headless(widthDp = 320, heightDp = 320, density = 1f) {
                MaterialTheme {
                    Box(Modifier.fillMaxSize().padding(16.dp)) {
                        Box(Modifier.size(40.dp).anchor(anchorRef))
                        DropdownMenu(expanded = true, onDismissRequest = {}, anchor = anchorRef) {
                            DropdownMenuItem(
                                text = { Text("Archive") },
                                onClick = { clicked++ },
                                modifier = Modifier.focusRequester(focusReq),
                                enabled = enabled,
                            )
                        }
                    }
                }
            }
            .use { app ->
                app.settle()
                val provider = checkNotNull(app.host.accessibilityNodeProvider)
                val disabledInfo = a11yNodes(provider).first { it.text?.toString() == "Archive" }
                assertFalse(
                    disabledInfo.isEnabled,
                    "Disabled DropdownMenuItem must report disabled to TalkBack",
                )
                assertFalse(
                    disabledInfo.isFocusable,
                    "Disabled DropdownMenuItem must be unfocusable",
                )

                focusReq.requestFocus()
                app.settle()
                assertFalse(
                    a11yNodes(provider).first { it.text?.toString() == "Archive" }.isFocused,
                    "Disabled DropdownMenuItem must reject focus",
                )

                enabled = true
                app.settle()
                val enabledInfo = a11yNodes(provider).first { it.text?.toString() == "Archive" }
                assertTrue(
                    enabledInfo.isEnabled,
                    "Re-enabled DropdownMenuItem must report enabled live",
                )
                assertTrue(
                    enabledInfo.isFocusable,
                    "Re-enabled DropdownMenuItem must become focusable live",
                )

                focusReq.requestFocus()
                app.settle()
                assertTrue(
                    a11yNodes(provider).first { it.text?.toString() == "Archive" }.isFocused,
                    "Re-enabled DropdownMenuItem must accept focus",
                )
                app.tap("Archive")
                app.settle()
                assertEquals(1, clicked)
            }
    }

    @Test
    fun cg04_smallMaterial3Controls_have48dpExpandedTouchTargetsAndAcceptOutsideTaps() {
        var checked by signal(false)
        var switchOn by signal(false)
        var chipSelected by signal(false)
        var fabClicks = 0
        headless(widthDp = 360, heightDp = 420, density = 1f) {
                MaterialTheme {
                    Column(Modifier.fillMaxSize().padding(24.dp)) {
                        Box(Modifier.padding(bottom = 24.dp)) {
                            Checkbox(
                                checked = checked,
                                onCheckedChange = { checked = it },
                                modifier = Modifier.contentDescription("Agree"),
                            )
                        }
                        Box(Modifier.padding(bottom = 24.dp)) {
                            Switch(
                                checked = switchOn,
                                onCheckedChange = { switchOn = it },
                                modifier = Modifier.contentDescription("Alerts"),
                            )
                        }
                        Box(Modifier.padding(bottom = 24.dp)) {
                            FilterChip(
                                selected = chipSelected,
                                onClick = { chipSelected = !chipSelected },
                                label = { Text("Active") },
                            )
                        }
                        Box(Modifier.padding(bottom = 24.dp)) {
                            SmallFloatingActionButton(
                                onClick = { fabClicks++ },
                                modifier = Modifier.contentDescription("Quick add"),
                            ) {
                                Text("+")
                            }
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
                assertMin48("Agree")
                assertMin48("Alerts")
                assertMin48("Active")
                assertMin48("Quick add")

                // SmallFAB visual size stays 40x40dp, yet tapping 3dp above its top edge fires
                // onClick.
                val fabVisual = app.find("Quick add")
                assertEquals(40f, fabVisual.width, 0.5f)
                assertEquals(40f, fabVisual.height, 0.5f)
                app.tap(fabVisual.centerX, fabVisual.top - 3f)
                app.settle()
                assertEquals(
                    1,
                    fabClicks,
                    "Tap 3dp outside 40dp SmallFAB (inside 48dp target) must fire",
                )

                // FilterChip visual height stays 32dp, yet tapping 6dp above its top edge toggles
                // it.
                val chipVisual = app.findAll { it.role == crow.ui.node.LNode.ROLE_CHECKBOX }[1]
                assertEquals(32f, chipVisual.height, 0.5f)
                app.tap(chipVisual.centerX, chipVisual.top - 6f)
                app.settle()
                assertTrue(
                    chipSelected,
                    "Tap 6dp outside 32dp FilterChip (inside 48dp target) must toggle",
                )
            }
    }

    @Test
    fun cg02_snackbarAndBannerHosts_attachTimeoutScaler() {
        val snackbarState = SnackbarHostState()
        val bannerState = NotificationBannerHostState()
        headless(widthDp = 360, heightDp = 240, density = 1f) {
                MaterialTheme {
                    Box(Modifier.fillMaxSize()) {
                        SnackbarHost(snackbarState)
                        NotificationBannerHost(bannerState)
                    }
                }
            }
            .use { app ->
                app.settle()
                assertNotNull(
                    snackbarState.queue.timeoutScaler,
                    "SnackbarHost must wire timeoutScaler()",
                )
                assertNotNull(
                    bannerState.timeoutScaler,
                    "NotificationBannerHost must wire timeoutScaler()",
                )
            }
    }

    @Test
    fun cg06_rippleOutsideClickable_usesDarkSchemeInDarkMode() {
        val interaction = Interaction()
        val dark = darkColorScheme()
        headless(widthDp = 80, heightDp = 80, density = 1f) {
                MaterialTheme(colorScheme = dark) {
                    // Intentionally NO .clickable — tests LNode.setIndication capturing the current
                    // owner.
                    Box(
                        Modifier.size(80.dp)
                            .background(0xFF000000.toInt())
                            .interaction(interaction)
                            .indication(interaction, ripple())
                    )
                }
            }
            .use { app ->
                app.settle()
                val idlePixel = app.pixels().getPixel(40, 40)
                assertEquals(0xFF000000.toInt(), idlePixel)

                // Dragged state layer uses 16% of darkScheme.onSurface (light grey/white) over
                // black.
                // If setIndication forgot the owner, MaterialTheme.colorScheme would fall back to
                // the
                // light scheme's near-black onSurface (0xFF1D1B20), producing near-zero brightness.
                interaction.set(Interaction.DRAGGED, true)
                app.settle()
                val draggedPixel = app.pixels().getPixel(40, 40)
                val r = (draggedPixel ushr 16) and 0xFF
                val g = (draggedPixel ushr 8) and 0xFF
                val b = draggedPixel and 0xFF
                assertTrue(
                    r >= 25 && g >= 25 && b >= 25,
                    "Ripple outside .clickable in dark mode must use dark scheme's light onSurface, got 0x${draggedPixel.toUInt().toString(16)}",
                )
            }
    }
}
