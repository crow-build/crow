package crow.material3

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.KeyEvent
import crow.color.withAlpha
import crow.signals.Read
import crow.signals.getValue
import crow.signals.onCleanup
import crow.signals.setValue
import crow.signals.signal
import crow.ui.Alignment
import crow.ui.AnchorRef
import crow.ui.Box
import crow.ui.Column
import crow.ui.LocalContentColor
import crow.ui.LocalOverlay
import crow.ui.Modifier
import crow.ui.OverlayPhase
import crow.ui.OverlayScope
import crow.ui.PopupAlignment
import crow.ui.PopupSide
import crow.ui.Text
import crow.ui.align
import crow.ui.anchor
import crow.ui.background
import crow.ui.clickable
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.node.LNode
import crow.ui.padding
import crow.ui.size
import crow.ui.test.headless
import java.io.File
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class MenusTest {

    @Test
    fun itemsMatchWidestItemWithinM3WidthBounds() {
        // 1. Short items clamp up to M3 MinWidth (112 dp) and every item fills that width.
        val shortAnchor = AnchorRef()
        headless(widthDp = 411, heightDp = 891, density = 2f) {
                MaterialTheme {
                    Box(Modifier.fillMaxSize()) {
                        Text("Anchor", modifier = Modifier.padding(24.dp).anchor(shortAnchor))
                        DropdownMenu(expanded = true, onDismissRequest = {}, anchor = shortAnchor) {
                            DropdownMenuItem(
                                text = { Text("Cut") },
                                onClick = {},
                                modifier = Modifier.background(0x11000001),
                            )
                            DropdownMenuItem(
                                text = { Text("Copy") },
                                onClick = {},
                                modifier = Modifier.background(0x11000002),
                            )
                        }
                    }
                }
            }
            .use { app ->
                app.settle()
                val menu =
                    app.findAll { it.background == lightColorScheme().surfaceContainer }.single()
                val cut = app.findAll { it.background == 0x11000001 }.single()
                val copy = app.findAll { it.background == 0x11000002 }.single()

                assertEquals(
                    112f,
                    menu.width,
                    1f,
                    "Short menu should clamp to M3 MinWidth (112 dp)",
                )
                assertEquals(menu.width, cut.width, 0.5f, "First item should fill the menu width")
                assertEquals(menu.width, copy.width, 0.5f, "Second item should fill the menu width")
                assertTrue(
                    cut.height >= 47.5f,
                    "Menu item must meet 48 dp min height, got ${cut.height}",
                )
                assertTrue(
                    copy.height >= 47.5f,
                    "Menu item must meet 48 dp min height, got ${copy.height}",
                )
            }

        // 2. Medium widest item sizes the menu between 112 dp and 280 dp; short items and divider
        // match it.
        val mediumAnchor = AnchorRef()
        headless(widthDp = 411, heightDp = 891, density = 2f) {
                MaterialTheme {
                    Box(Modifier.fillMaxSize()) {
                        Text("Anchor", modifier = Modifier.padding(24.dp).anchor(mediumAnchor))
                        DropdownMenu(
                            expanded = true,
                            onDismissRequest = {},
                            anchor = mediumAnchor,
                        ) {
                            DropdownMenuItem(
                                text = { Text("Cut") },
                                onClick = {},
                                modifier = Modifier.background(0x11000011),
                            )
                            DropdownMenuItem(
                                text = { Text("Move to archive folder") },
                                onClick = {},
                                modifier = Modifier.background(0x11000012),
                            )
                            HorizontalDivider()
                            DropdownMenuItem(
                                text = { Text("Delete") },
                                onClick = {},
                                modifier = Modifier.background(0x11000013),
                            )
                        }
                    }
                }
            }
            .use { app ->
                app.settle()
                val scheme = lightColorScheme()
                val menu = app.findAll { it.background == scheme.surfaceContainer }.single()
                val cut = app.findAll { it.background == 0x11000011 }.single()
                val move = app.findAll { it.background == 0x11000012 }.single()
                val delete = app.findAll { it.background == 0x11000013 }.single()
                val divider = app.findAll { it.background == scheme.outlineVariant }.single()

                assertTrue(
                    menu.width > 125f && menu.width < 275f,
                    "Medium menu should wrap to widest item strictly between 112 dp and 280 dp, got ${menu.width}",
                )
                assertEquals(
                    menu.width,
                    cut.width,
                    0.5f,
                    "Short item should match widest item's width",
                )
                assertEquals(menu.width, move.width, 0.5f, "Widest item should match menu width")
                assertEquals(
                    menu.width,
                    delete.width,
                    0.5f,
                    "Trailing short item should match menu width",
                )
                assertEquals(
                    menu.width,
                    divider.width,
                    0.5f,
                    "HorizontalDivider should span the exact menu width",
                )
            }

        // 3. Very long item caps at M3 MaxWidth (280 dp).
        val wideAnchor = AnchorRef()
        headless(widthDp = 600, heightDp = 800, density = 2f) {
                MaterialTheme {
                    Box(Modifier.fillMaxSize()) {
                        Text("Anchor", modifier = Modifier.padding(24.dp).anchor(wideAnchor))
                        DropdownMenu(expanded = true, onDismissRequest = {}, anchor = wideAnchor) {
                            DropdownMenuItem(
                                text = {
                                    Text(
                                        "An intentionally very long menu item label that exceeds two hundred eighty dp"
                                    )
                                },
                                onClick = {},
                                modifier = Modifier.background(0x11000021),
                            )
                            DropdownMenuItem(
                                text = { Text("Short") },
                                onClick = {},
                                modifier = Modifier.background(0x11000022),
                            )
                        }
                    }
                }
            }
            .use { app ->
                app.settle()
                val menu =
                    app.findAll { it.background == lightColorScheme().surfaceContainer }.single()
                val wide = app.findAll { it.background == 0x11000021 }.single()
                val short = app.findAll { it.background == 0x11000022 }.single()

                assertEquals(280f, menu.width, 1f, "Wide menu should cap at M3 MaxWidth (280 dp)")
                assertEquals(280f, wide.width, 1f)
                assertEquals(280f, short.width, 1f)
            }
    }

    @Test
    fun dismissalPathsOutsideTapBackEscapeItemClickAndNoScrim() {
        val anchor = AnchorRef()
        var expanded by signal(false)
        var dismissCount = 0
        var behindClicks = 0
        var picked by signal("none")

        headless(widthDp = 411, heightDp = 891, density = 2f) {
                MaterialTheme {
                    Box(Modifier.fillMaxSize()) {
                        Text(
                            "Trigger",
                            modifier =
                                Modifier.align(Alignment.TopStart)
                                    .padding(24.dp)
                                    .anchor(anchor)
                                    .padding(8.dp),
                        )
                        Text(
                            "Behind action",
                            modifier =
                                Modifier.align(Alignment.BottomStart)
                                    .padding(24.dp)
                                    .clickable { behindClicks++ }
                                    .padding(12.dp),
                        )
                        DropdownMenu(
                            expanded = expanded,
                            onDismissRequest = {
                                dismissCount++
                                expanded = false
                            },
                            anchor = anchor,
                        ) {
                            DropdownMenuItem(
                                text = { Text("Rename") },
                                onClick = {
                                    picked = "rename"
                                    expanded = false
                                },
                            )
                            DropdownMenuItem(
                                text = { Text("Duplicate") },
                                onClick = {
                                    picked = "duplicate"
                                    expanded = false
                                },
                            )
                        }
                    }
                }
            }
            .use { app ->
                app.settle()
                val behind = app.find("Behind action")

                expanded = true
                app.settle()
                val scheme = lightColorScheme()
                val menu = app.findAll { it.background == scheme.surfaceContainer }.single()

                // Modal menu marks content behind inert for accessibility and draws no scrim.
                assertNull(
                    app.findOrNull("Behind action"),
                    "Content behind modal menu must be inert",
                )
                val scrims = app.findAll { it.background == scheme.scrim.withAlpha(0.32f) }
                assertTrue(scrims.isEmpty(), "DropdownMenu must not draw a scrim")

                // 1. Tapping top 8 dp padding inside the menu does NOT dismiss it.
                app.tap(menu.centerX, menu.top + 3f)
                app.settle()
                assertTrue(expanded, "Tap on blank menu padding should not dismiss")
                assertEquals(0, dismissCount)

                // 2. Outside tap over a behind button dismisses the menu and blocks the behind
                // action.
                app.tap(behind.centerX, behind.centerY)
                app.settle()
                assertFalse(expanded, "Outside tap should dismiss menu")
                assertEquals(1, dismissCount)
                assertEquals(
                    0,
                    behindClicks,
                    "Modal menu must consume outside taps so behind content is not activated",
                )
                assertNull(app.findOrNull("Rename"))

                // 3. Behind button works once the menu is closed.
                app.tap(behind.centerX, behind.centerY)
                app.settle()
                assertEquals(1, behindClicks)

                // 4. Back press dismisses.
                expanded = true
                app.settle()
                assertNotNull(app.findOrNull("Rename"))
                assertTrue(app.back(), "Back press should be consumed by open modal menu")
                app.settle()
                assertFalse(expanded, "Back press should dismiss menu")
                assertEquals(2, dismissCount)

                // 5. Escape key dismisses.
                expanded = true
                app.settle()
                app.key(KeyEvent.KEYCODE_ESCAPE)
                app.settle()
                assertFalse(expanded, "Escape key should dismiss menu")
                assertEquals(3, dismissCount)

                // 6. Item click fires onClick and closes when caller sets expanded = false.
                expanded = true
                app.settle()
                app.tap("Duplicate")
                app.settle()
                assertEquals("duplicate", picked)
                assertFalse(expanded)
                assertNull(app.findOrNull("Duplicate"))
            }
    }

    @Test
    fun disabledItemDoesNotFireOrDismissAndFollowsLiveEnabledChanges() {
        val anchor = AnchorRef()
        var expanded by signal(true)
        var canDelete by signal(false)
        var deleteClicks = 0
        var dismissCount = 0
        var labelMounts = 0
        var deleteColorRead: Read<Int>? = null

        headless(widthDp = 411, heightDp = 891, density = 2f) {
                MaterialTheme {
                    Box(Modifier.fillMaxSize()) {
                        Text("Trigger", modifier = Modifier.padding(24.dp).anchor(anchor))
                        DropdownMenu(
                            expanded = expanded,
                            onDismissRequest = {
                                dismissCount++
                                expanded = false
                            },
                            anchor = anchor,
                        ) {
                            DropdownMenuItem(
                                text = { Text("Rename") },
                                onClick = { expanded = false },
                            )
                            DropdownMenuItem(
                                text = {
                                    labelMounts++
                                    deleteColorRead = LocalContentColor.current
                                    Text("Delete")
                                },
                                enabled = canDelete,
                                onClick = {
                                    deleteClicks++
                                    expanded = false
                                },
                                modifier = Modifier.background(0x11000033),
                            )
                        }
                    }
                }
            }
            .use { app ->
                app.settle()
                val scheme = lightColorScheme()
                val deleteRow = findNode(app.root) { it.background == 0x11000033 }
                assertNotNull(deleteRow)
                assertFalse(
                    deleteRow.isEnabled,
                    "Disabled menu item must report isEnabled == false for accessibility",
                )
                assertEquals(
                    scheme.onSurface.withAlpha(0.38f),
                    deleteColorRead?.peek(),
                    "Disabled menu item text must use onSurface at 38% alpha",
                )

                // Tapping the disabled item neither fires onClick nor dismisses the menu.
                app.tap("Delete")
                app.settle()
                assertEquals(0, deleteClicks, "Disabled item must not fire onClick")
                assertEquals(0, dismissCount, "Tapping disabled item must not dismiss menu")
                assertTrue(expanded, "Menu must stay open when disabled item is tapped")

                // Enabling live updates accessibility state, color, and clickability without
                // remounting.
                canDelete = true
                app.settle()
                assertEquals(1, labelMounts, "Toggling enabled must not remount menu item")
                assertTrue(
                    deleteRow.isEnabled,
                    "Re-enabled menu item must report isEnabled == true",
                )
                assertEquals(
                    scheme.onSurface,
                    deleteColorRead?.peek(),
                    "Re-enabled menu item must use onSurface",
                )

                app.tap("Delete")
                app.settle()
                assertEquals(1, deleteClicks)
                assertFalse(expanded)
            }
    }

    @Test
    fun leadingAndTrailingIconsTintAndAlignToMenuEdges() {
        val anchor = AnchorRef()
        var capturedLeadingColor = 0
        var capturedTrailingColor = 0
        var capturedDisabledLeadingColor = 0
        var capturedDisabledTrailingColor = 0

        headless(widthDp = 411, heightDp = 891, density = 2f) {
                MaterialTheme {
                    Box(Modifier.fillMaxSize()) {
                        Text("Trigger", modifier = Modifier.padding(24.dp).anchor(anchor))
                        DropdownMenu(expanded = true, onDismissRequest = {}, anchor = anchor) {
                            DropdownMenuItem(
                                text = { Text("Share with team members") },
                                onClick = {},
                                leadingIcon = {
                                    capturedLeadingColor = LocalContentColor.current?.peek() ?: 0
                                    Box(Modifier.size(24.dp).background(0xFF112233.toInt()))
                                },
                                trailingIcon = {
                                    capturedTrailingColor = LocalContentColor.current?.peek() ?: 0
                                    Box(Modifier.size(20.dp).background(0xFF445566.toInt()))
                                },
                            )
                            DropdownMenuItem(
                                text = { Text("Cut") },
                                onClick = {},
                                enabled = false,
                                leadingIcon = {
                                    capturedDisabledLeadingColor =
                                        LocalContentColor.current?.peek() ?: 0
                                    Box(Modifier.size(24.dp).background(0xFF778899.toInt()))
                                },
                                trailingIcon = {
                                    capturedDisabledTrailingColor =
                                        LocalContentColor.current?.peek() ?: 0
                                    Text("⌘X")
                                },
                            )
                        }
                    }
                }
            }
            .use { app ->
                app.settle()
                val scheme = lightColorScheme()
                val menu = app.findAll { it.background == scheme.surfaceContainer }.single()
                val leading = app.findAll { it.background == 0xFF112233.toInt() }.single()
                val trailing = app.findAll { it.background == 0xFF445566.toInt() }.single()
                val shortcut = app.find("⌘X")
                val shareText = app.find("Share with team members")

                assertEquals(
                    scheme.onSurfaceVariant,
                    capturedLeadingColor,
                    "Leading icon should receive onSurfaceVariant",
                )
                assertEquals(
                    scheme.onSurfaceVariant,
                    capturedTrailingColor,
                    "Trailing icon should receive onSurfaceVariant",
                )
                assertEquals(scheme.onSurface.withAlpha(0.38f), capturedDisabledLeadingColor)
                assertEquals(scheme.onSurface.withAlpha(0.38f), capturedDisabledTrailingColor)

                assertTrue(
                    leading.right < shareText.left,
                    "Leading icon should sit before label text",
                )
                assertTrue(
                    shareText.right < trailing.left,
                    "Trailing icon should sit after label text",
                )
                // Both trailing slots align flush against the menu's trailing 12 dp padding, even
                // on the shorter "Cut" item.
                assertTrue(
                    abs(trailing.right - (menu.right - 12f)) < 2f,
                    "Trailing icon should align to menu trailing edge (trailing.right=${trailing.right}, menu.right=${menu.right})",
                )
                assertTrue(
                    abs(shortcut.right - (menu.right - 12f)) < 2f,
                    "Shorter item's trailing shortcut should still align to menu trailing edge (shortcut.right=${shortcut.right}, menu.right=${menu.right})",
                )
            }
    }

    @Test
    fun menuFlippingAboveNearBottomKeepsTransformOriginAtBottomEdge() {
        val bgWhite = 0xFFFFFFFF.toInt()
        val menuBlue = 0xFF1E40AF.toInt()

        // 1. Anchor near top: opens below with originY = 0f. Mid-enter, top edge stays pinned while
        //    the bottom edge is still shrunk inward (so a pixel right inside menu.top is tinted,
        //    while a pixel right inside menu.bottom is still pure white background).
        val topAnchor = AnchorRef()
        var topOpen by signal(false)
        var topScope: OverlayScope? = null

        headless(widthDp = 411, heightDp = 891, density = 2f) {
                MaterialTheme {
                    Box(Modifier.fillMaxSize().background(bgWhite)) {
                        Text(
                            "Top trigger",
                            modifier =
                                Modifier.align(Alignment.TopStart).padding(24.dp).anchor(topAnchor),
                        )
                        DropdownMenu(
                            expanded = topOpen,
                            onDismissRequest = { topOpen = false },
                            anchor = topAnchor,
                            containerColor = menuBlue,
                        ) {
                            topScope = LocalOverlay.current
                            DropdownMenuItem(text = { Text("First") }, onClick = {})
                            DropdownMenuItem(text = { Text("Second") }, onClick = {})
                            DropdownMenuItem(text = { Text("Third") }, onClick = {})
                        }
                    }
                }
            }
            .use { app ->
                topOpen = true
                app.frames(2)

                val placed = topScope?.placement?.peek()
                assertNotNull(placed, "Placement should be resolved after initial layout")
                assertEquals(PopupSide.Below, placed.side)
                assertEquals(0f, placed.originX, 0.001f)
                assertEquals(0f, placed.originY, 0.001f)

                val p = topScope?.progress?.peek() ?: 1f
                assertTrue(p > 0f && p < 0.85f, "Expected mid-enter progress, got $p")

                val menuBounds = app.findAll { it.background == menuBlue }.single()
                val bmp = Bitmap.createBitmap(app.widthPx, app.heightPx, Bitmap.Config.ARGB_8888)
                try {
                    app.host.draw(Canvas(bmp))
                    val xPx = ((menuBounds.left + 8f) * app.density).roundToInt()
                    val topEdgePx = ((menuBounds.top + 1f) * app.density).roundToInt()
                    val bottomEdgePx = ((menuBounds.bottom - 1f) * app.density).roundToInt()
                    assertNotEquals(
                        bgWhite,
                        bmp.getPixel(xPx, topEdgePx),
                        "Menu opening below (originY = 0) must keep its top edge pinned while growing",
                    )
                    assertEquals(
                        bgWhite,
                        bmp.getPixel(xPx, bottomEdgePx),
                        "Menu opening below (originY = 0) should still be growing toward its bottom edge mid-enter",
                    )
                } finally {
                    bmp.recycle()
                }
            }

        // 2. Anchor near bottom-end: flips above with originY = 1f, originX = 1f. Mid-enter, the
        //    bottom-end corner stays pinned while the top-start edge is still shrunk inward.
        val bottomAnchor = AnchorRef()
        var bottomOpen by signal(false)
        var bottomScope: OverlayScope? = null

        headless(widthDp = 411, heightDp = 891, density = 2f) {
                MaterialTheme {
                    Box(Modifier.fillMaxSize().background(bgWhite)) {
                        Text(
                            "Bottom trigger",
                            modifier =
                                Modifier.align(Alignment.BottomEnd)
                                    .padding(24.dp)
                                    .anchor(bottomAnchor),
                        )
                        DropdownMenu(
                            expanded = bottomOpen,
                            onDismissRequest = { bottomOpen = false },
                            anchor = bottomAnchor,
                            alignment = PopupAlignment.End,
                            containerColor = menuBlue,
                        ) {
                            bottomScope = LocalOverlay.current
                            DropdownMenuItem(text = { Text("One") }, onClick = {})
                            DropdownMenuItem(text = { Text("Two") }, onClick = {})
                            DropdownMenuItem(text = { Text("Three") }, onClick = {})
                        }
                    }
                }
            }
            .use { app ->
                app.settle()
                val trigger = app.find("Bottom trigger")

                bottomOpen = true
                app.frames(2)

                val placed = bottomScope?.placement?.peek()
                assertNotNull(placed, "Placement should be resolved after initial layout")
                assertEquals(
                    PopupSide.Above,
                    placed.side,
                    "Menu near bottom edge must flip above anchor",
                )
                assertEquals(
                    1f,
                    placed.originX,
                    0.001f,
                    "End-aligned menu must anchor originX at 1f",
                )
                assertEquals(
                    1f,
                    placed.originY,
                    0.001f,
                    "Flipped-above menu must anchor originY at 1f",
                )

                val p = bottomScope?.progress?.peek() ?: 1f
                assertTrue(p > 0f && p < 0.85f, "Expected mid-enter progress, got $p")

                val menuBounds = app.findAll { it.background == menuBlue }.single()
                val bmp = Bitmap.createBitmap(app.widthPx, app.heightPx, Bitmap.Config.ARGB_8888)
                try {
                    app.host.draw(Canvas(bmp))
                    val xPx = ((menuBounds.right - 8f) * app.density).roundToInt()
                    val topEdgePx = ((menuBounds.top + 1f) * app.density).roundToInt()
                    val bottomEdgePx = ((menuBounds.bottom - 1f) * app.density).roundToInt()
                    assertNotEquals(
                        bgWhite,
                        bmp.getPixel(xPx, bottomEdgePx),
                        "Menu flipped above (originY = 1) must keep its bottom edge pinned while growing upward",
                    )
                    assertEquals(
                        bgWhite,
                        bmp.getPixel(xPx, topEdgePx),
                        "Menu flipped above (originY = 1) should still be growing upward toward its top edge mid-enter",
                    )
                } finally {
                    bmp.recycle()
                }

                app.settle()
                val settledMenu = app.findAll { it.background == menuBlue }.single()
                assertTrue(
                    settledMenu.bottom <= trigger.top + 1f,
                    "Flipped menu bottom (${settledMenu.bottom}) should sit at or above anchor top (${trigger.top})",
                )
            }
    }

    @Test
    fun enterExitMotionReversesMidExitAndThemeSwitchRecolorsWithoutRemount() {
        val anchor = AnchorRef()
        val scheme = lightColorScheme()
        var expanded by signal(false)
        var mounts = 0
        var unmounts = 0
        var latestScope: OverlayScope? = null
        var textColorRead: Read<Int>? = null

        headless(widthDp = 411, heightDp = 891, density = 2f) {
                MaterialTheme(colorScheme = scheme) {
                    Box(Modifier.fillMaxSize()) {
                        Text("Trigger", modifier = Modifier.padding(24.dp).anchor(anchor))
                        DropdownMenu(
                            expanded = expanded,
                            onDismissRequest = { expanded = false },
                            anchor = anchor,
                        ) {
                            latestScope = LocalOverlay.current
                            DropdownMenuItem(
                                text = {
                                    mounts++
                                    textColorRead = LocalContentColor.current
                                    onCleanup { unmounts++ }
                                    Text("Refresh")
                                },
                                onClick = { expanded = false },
                            )
                        }
                    }
                }
            }
            .use { app ->
                app.settle()
                assertEquals(0, mounts)

                expanded = true
                app.settle()
                assertEquals(1, mounts)
                assertEquals(OverlayPhase.Open, latestScope?.phase?.peek())
                assertEquals(
                    1,
                    app.findAll { it.background == lightColorScheme().surfaceContainer }.size,
                )
                assertEquals(lightColorScheme().onSurface, textColorRead?.peek())

                // Live theme switch recolors container and text without remounting.
                scheme.applyFrom(darkColorScheme())
                app.frames(2)
                assertEquals(1, mounts, "Theme switch must not remount open menu")
                assertEquals(
                    1,
                    app.findAll { it.background == darkColorScheme().surfaceContainer }.size,
                )
                assertEquals(darkColorScheme().onSurface, textColorRead?.peek())

                // Mid-exit reversal keeps the same mount alive.
                expanded = false
                app.frames(2)
                assertEquals(0, unmounts)
                assertEquals(OverlayPhase.Exiting, latestScope?.phase?.peek())

                expanded = true
                app.settle()
                assertEquals(1, mounts, "Reopening mid-exit should reuse the same mount")
                assertEquals(0, unmounts)
                assertEquals(OverlayPhase.Open, latestScope?.phase?.peek())

                // Full close unmounts once exit settles.
                expanded = false
                app.settle()
                assertEquals(1, unmounts)
                assertNull(app.findOrNull("Refresh"))
            }
    }

    @Test
    fun headlessRendersLightAndDark() {
        val outDir = File("build/reports/menus-headless").apply { mkdirs() }
        for ((name, scheme) in listOf("light" to lightColorScheme(), "dark" to darkColorScheme())) {
            val anchor = AnchorRef()
            headless(widthDp = 411, heightDp = 891, density = 2f) {
                    MaterialTheme(colorScheme = scheme) {
                        Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface)) {
                            Column(Modifier.padding(24.dp)) {
                                Text(
                                    "Document actions",
                                    style = MaterialTheme.typography.titleLarge,
                                )
                                FilledTonalButton(
                                    onClick = {},
                                    modifier = Modifier.padding(top = 12.dp).anchor(anchor),
                                ) {
                                    Text("More options")
                                }
                            }
                            DropdownMenu(
                                expanded = true,
                                onDismissRequest = {},
                                anchor = anchor,
                            ) {
                                DropdownMenuItem(
                                    text = { Text("Rename") },
                                    onClick = {},
                                    leadingIcon = {
                                        Box(
                                            Modifier.size(18.dp)
                                                .background(LocalContentColor.current?.value ?: 0)
                                        )
                                    },
                                    trailingIcon = { Text("F2") },
                                )
                                DropdownMenuItem(
                                    text = { Text("Duplicate item") },
                                    onClick = {},
                                    leadingIcon = {
                                        Box(
                                            Modifier.size(18.dp)
                                                .background(LocalContentColor.current?.value ?: 0)
                                        )
                                    },
                                    trailingIcon = { Text("⌘D") },
                                )
                                HorizontalDivider()
                                DropdownMenuItem(
                                    text = { Text("Archive") },
                                    enabled = false,
                                    onClick = {},
                                    leadingIcon = {
                                        Box(
                                            Modifier.size(18.dp)
                                                .background(LocalContentColor.current?.value ?: 0)
                                        )
                                    },
                                )
                            }
                        }
                    }
                }
                .use { app ->
                    app.settle()
                    val png = app.png(File(outDir, "dropdown-menu-$name.png"))
                    assertTrue(
                        png.exists() && png.length() > 0L,
                        "Expected non-empty $name render PNG",
                    )
                }
        }
    }

    private fun findNode(node: LNode, predicate: (LNode) -> Boolean): LNode? {
        if (predicate(node)) return node
        for (i in 0 until node.childCount) {
            val hit = findNode(node.child(i), predicate)
            if (hit != null) return hit
        }
        return null
    }
}
