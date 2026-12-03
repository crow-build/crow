package crow.lens

import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.symbols.Symbols
import crow.symbols.rounded.Home
import crow.symbols.rounded.LibraryMusic
import crow.symbols.rounded.Search
import crow.ui.Column
import crow.ui.Icon
import crow.ui.Modifier
import crow.ui.Text
import crow.ui.dp
import crow.ui.node.LNode
import crow.ui.test.headless
import crow.ui.width
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Lens components on a real host: behavior from core, the look from Lens. */
@RunWith(RobolectricTestRunner::class)
class LensTest {
    @Test
    fun buttonsOfEveryVariantClickAndADisabledOneDoesNot() {
        val taps = ArrayList<String>()
        var enabled by signal(false)
        headless {
            LensTheme {
                Column {
                    for (v in ButtonVariant.entries) Button(
                        onClick = { taps += v.name },
                        variant = v,
                    ) {
                        Text(v.name)
                    }
                    Button(onClick = { taps += "off" }, enabled = enabled) { Text("Off") }
                }
            }
        }
            .use { app ->
                app.settle()
                for (v in ButtonVariant.entries) app.tap(v.name)
                app.tap("Off")
                assertEquals(ButtonVariant.entries.map { it.name }, taps)
                enabled = true
                app.settle()
                app.tap("Off")
                assertEquals("off", taps.last())
            }
    }

    @Test
    fun aSegmentedControlSelectsWhatIsTapped() {
        var selected by signal(0)
        headless {
            LensTheme {
                SegmentedControl(
                    listOf("Day", "Week", "Month"),
                    selected,
                    onSelect = { selected = it },
                )
            }
        }
            .use { app ->
                app.settle()
                app.tap("Month")
                assertEquals(2, selected)
                app.settle()
                app.tap("Day")
                assertEquals(0, selected)
            }
    }

    @Test
    fun aSwitchTogglesOnATap() {
        var on by signal(false)
        headless {
            LensTheme { Switch(on, onCheckedChange = { on = it }) }
        }
            .use { app ->
                app.settle()
                app.tap(20f, 15f)
                assertTrue(on)
                app.settle()
                app.tap(20f, 15f)
                assertEquals(false, on)
            }
    }

    @Test
    fun aTappableListRowCallsBackAndATabBarSelects() {
        var opened = 0
        var tab by signal(0)
        headless {
            LensTheme {
                Column {
                    ListGroup(header = "General") {
                        ListRow("About", onClick = { opened++ }, divider = false)
                    }
                    TabBar(
                        listOf(
                            TabItem("Home", Symbols.Rounded.Home),
                            TabItem("Library", Symbols.Rounded.LibraryMusic),
                        ),
                        tab,
                        onSelect = { tab = it },
                    )
                }
            }
        }
            .use { app ->
                app.settle()
                app.tap("About")
                assertEquals(1, opened)
                app.tap("Library")
                assertEquals(1, tab)
            }
    }

    @Test
    fun colorsFollowDarkModeAndTheAccentLive() {
        var dark by signal(false)
        var accent by signal(LensColors.Blue)
        var colors: LensColors? = null
        headless {
            LensTheme(dark = dark, accent = accent) { colors = Lens.colors }
        }
            .use { app ->
                app.settle()
                val c = colors!!
                assertEquals(0xFFFFFFFF.toInt(), c.background)
                val lightBlue = c.accent
                dark = true
                accent = LensColors.Pink
                app.settle()
                assertEquals(0xFF09090B.toInt(), c.background)
                assertTrue(c.accent != lightBlue, "accent must update live when changed")
                assertTrue(
                    crow.color.ColorContrast.wcagRatio(c.accent, c.secondaryBackground) >=
                        crow.color.ColorContrast.WCAG_AA
                )
                assertTrue(
                    crow.color.ColorContrast.wcagRatio(c.onAccent, c.accent) >=
                        crow.color.ColorContrast.WCAG_AA
                )
            }
    }

    @Test
    fun tabBarOnlyBouncesTheNewlySelectedTabIcon() {
        var tab by signal(0)
        headless(widthDp = 360, heightDp = 120, density = 1f) {
                LensTheme {
                    TabBar(
                        items =
                            listOf(
                                TabItem("Home", Symbols.Rounded.Home),
                                TabItem("Library", Symbols.Rounded.LibraryMusic),
                                TabItem("Search", Symbols.Rounded.Search),
                            ),
                        selected = tab,
                        onSelect = { tab = it },
                    )
                }
            }
            .use { app ->
                app.settle()
                val icons = ArrayList<crow.ui.node.LNode>()
                app.findAll {
                    if (it.javaClass.simpleName == "IconNode") icons += it
                    false
                }
                assertEquals(3, icons.size)
                val getScale = icons[0].javaClass.getMethod("getEffectScale")

                app.tap("Library")
                assertEquals(1, tab)
                repeat(6) { app.frame(dtMillis = 16L) }

                val scales = icons.map { getScale.invoke(it) as Float }
                assertEquals(1f, scales[0], "deselected Home tab must not bounce: $scales")
                assertTrue(scales[1] > 1.05f, "newly selected Library tab must bounce: $scales")
                assertEquals(1f, scales[2], "untouched Search tab must not bounce: $scales")
            }
    }

    @Test
    fun draggingSegmentedControlAndTabBarSwitchesSelection() {
        var segment by signal(0)
        var tab by signal(0)
        headless(widthDp = 360, heightDp = 200, density = 1f) {
                LensTheme {
                    Column {
                        SegmentedControl(
                            listOf("Day", "Week", "Month"),
                            segment,
                            onSelect = { segment = it },
                        )
                        TabBar(
                            items =
                                listOf(
                                    TabItem("Home", Symbols.Rounded.Home),
                                    TabItem("Library", Symbols.Rounded.LibraryMusic),
                                    TabItem("Search", Symbols.Rounded.Search),
                                ),
                            selected = tab,
                            onSelect = { tab = it },
                        )
                    }
                }
            }
            .use { app ->
                app.settle()
                // Drag horizontally from Day (x=60) to Month (x=300) on SegmentedControl (y=18).
                app.drag(fromXDp = 60f, fromYDp = 18f, toXDp = 300f, toYDp = 18f, steps = 8)
                app.settle()
                assertEquals(2, segment, "dragging SegmentedControl should select Month")

                // Drag horizontally from Home (x=60) to Search (x=300) on TabBar (y=67).
                app.drag(fromXDp = 60f, fromYDp = 67f, toXDp = 300f, toYDp = 67f, steps = 8)
                app.settle()
                assertEquals(2, tab, "dragging TabBar should select Search")
            }
    }

    @Test
    fun buttonLaysOutIconAndLabelInCenteredRowWithSizeScaledGap() {
        val cases = listOf(ButtonSize.Sm to 6f, ButtonSize.Md to 8f, ButtonSize.Lg to 10f)
        headless(widthDp = 360, heightDp = 300, density = 1f) {
                LensTheme {
                    Column {
                        for ((size, _) in cases) {
                            Button(
                                onClick = {},
                                modifier = Modifier.width(240.dp),
                                size = size,
                            ) {
                                Icon(
                                    Symbols.Rounded.Home,
                                    size = 18.dp,
                                    contentDescription = "Icon-${size.name}",
                                )
                                Text("Save-${size.name}")
                            }
                        }
                    }
                }
            }
            .use { app ->
                app.settle()
                val buttons = app.findAll { it.role == LNode.ROLE_BUTTON }
                assertEquals(cases.size, buttons.size)
                cases.forEachIndexed { idx, (size, expectedGap) ->
                    val icon = app.find("Icon-${size.name}")
                    val label = app.find("Save-${size.name}")
                    val button = buttons[idx]

                    val gap = label.left - icon.right
                    assertTrue(
                        icon.right < label.left,
                        "${size.name}: icon (${icon.left}..${icon.right}) overlaps label (${label.left}..${label.right})",
                    )
                    assertTrue(
                        abs(gap - expectedGap) <= 1f,
                        "${size.name}: expected gap ~$expectedGap dp, got $gap dp",
                    )
                    assertTrue(
                        abs(icon.centerY - label.centerY) <= 1f,
                        "${size.name}: icon (${icon.centerY}) and label (${label.centerY}) must be vertically centered",
                    )
                    assertTrue(
                        abs(icon.centerY - button.centerY) <= 1f,
                        "${size.name}: content centerY (${icon.centerY}) must match button centerY (${button.centerY})",
                    )
                    val contentCenterX = (icon.left + label.right) / 2f
                    assertTrue(
                        abs(contentCenterX - button.centerX) <= 1f,
                        "${size.name}: content centerX ($contentCenterX) must match button centerX (${button.centerX})",
                    )
                }
            }
    }
}
