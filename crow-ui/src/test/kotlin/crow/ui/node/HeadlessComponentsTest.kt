package crow.ui.node

import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.style.style
import crow.ui.Alignment
import crow.ui.Arrangement
import crow.ui.Box
import crow.ui.ButtonBase
import crow.ui.Column
import crow.ui.FontWeight
import crow.ui.Modifier
import crow.ui.Row
import crow.ui.Text
import crow.ui.TextStyle
import crow.ui.ToggleBase
import crow.ui.background
import crow.ui.defaultMinSize
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.height
import crow.ui.heightIn
import crow.ui.padding
import crow.ui.requiredHeight
import crow.ui.requiredSize
import crow.ui.requiredWidth
import crow.ui.size
import crow.ui.sizeIn
import crow.ui.test.headless
import crow.ui.weight
import crow.ui.widthIn
import crow.ui.wrapContentHeight
import crow.ui.wrapContentSize
import crow.ui.wrapContentWidth
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Unstyled components mounted in a real host: what agents' Material components lean on. */
@RunWith(RobolectricTestRunner::class)
class HeadlessComponentsTest {
    @Test
    fun aButtonTakesTapsOnItsStylePaddingNotJustItsContent() {
        var taps = 0
        headless(widthDp = 300, heightDp = 200, density = 1f) {
                Column {
                    ButtonBase(
                        onClick = { taps++ },
                        style = style { padding(horizontal = 40.dp, vertical = 20.dp) },
                    ) {
                        Text("Go")
                    }
                }
            }
            .use { app ->
                app.settle()
                val label = app.find("Go")
                app.tap(label.left - 30f, label.centerY) // inside the padding, left of the text
                app.settle()
                assertEquals(1, taps)
            }
    }

    @Test
    fun aTabReportsSelectedNotCheckedAndAToggleTakesItsStylesTextStyle() {
        var on by signal(false)
        headless(widthDp = 300, heightDp = 200, density = 1f) {
                Column {
                    ToggleBase(
                        checked = on,
                        onCheckedChange = { on = it },
                        style =
                            style {
                                textStyle(
                                    TextStyle(fontSizeSp = 30f, fontWeight = FontWeight.Medium)
                                )
                            },
                        role = LNode.ROLE_TAB,
                    ) {
                        Text("Tab")
                    }
                }
            }
            .use { app ->
                app.settle()
                val tab = app.root.collect { it.role == LNode.ROLE_TAB }.single()
                val text =
                    app.root.collect { it is TextNode && it.text.toString() == "Tab" }.single()
                        as TextNode
                assertEquals(LNode.NOT_CHECKABLE, tab.checked)
                assertFalse(tab.selected)
                assertEquals(
                    30f,
                    text.style.sizePx,
                ) // density 1: the style's text style reached the content

                app.tap("Tab")
                app.settle()
                assertTrue(on)
                assertTrue(tab.selected)
                assertEquals(
                    LNode.NOT_CHECKABLE,
                    tab.checked,
                ) // TalkBack says "selected", not "checked"
            }
    }

    @Test
    fun weightedChildrenShareTheRowWidthLeftAfterTheGaps() {
        headless(widthDp = 300, heightDp = 200, density = 1f) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Box(Modifier.weight(1f).background(0xFFFF0000.toInt())) { Text("a") }
                    Box(Modifier.weight(1f).background(0xFFFF0000.toInt())) { Text("b") }
                    Box(Modifier.weight(1f).background(0xFFFF0000.toInt())) { Text("c") }
                }
            }
            .use { app ->
                app.settle()
                val boxes =
                    app.root.collect { it.kind == LNode.BOX && it.parent?.kind == LNode.ROW }
                assertEquals(
                    listOf(0, 102, 204),
                    boxes.map { it.x },
                ) // (300 - 2 × 8) / 3 = 94 each, 8 apart
                assertEquals(
                    298,
                    boxes.last().x + boxes.last().measuredWidth,
                ) // inside the row (2 px of rounding left)
            }
    }

    @Test
    fun intrinsicSizeConstraintModifiersFuseInCompiledUiScope() {
        headless(widthDp = 300, heightDp = 300, density = 1f) {
                Column {
                    // 0: widthIn + heightIn + sizeIn
                    Box(
                        Modifier.widthIn(min = 60.dp)
                            .heightIn(min = 48.dp)
                            .sizeIn(maxWidth = 120.dp, maxHeight = 90.dp)
                    ) {
                        Box(Modifier.size(20.dp, 15.dp)) {}
                    }
                    // 1: defaultMinSize
                    Box(Modifier.defaultMinSize(minWidth = 64.dp, minHeight = 40.dp)) {
                        Box(Modifier.size(10.dp, 10.dp)) {}
                    }
                    // 2: requiredSize (single + two-arg + requiredWidth + requiredHeight)
                    Box(Modifier.size(80.dp, 60.dp).requiredSize(40.dp)) {
                        Box(Modifier.fillMaxSize()) {}
                    }
                    Box(Modifier.size(80.dp, 60.dp).requiredSize(50.dp, 30.dp)) {
                        Box(Modifier.fillMaxSize()) {}
                    }
                    Box(Modifier.size(80.dp, 60.dp).requiredWidth(44.dp).requiredHeight(28.dp)) {
                        Box(Modifier.fillMaxSize()) {}
                    }
                    // 3: wrapContentSize + wrapContentWidth + wrapContentHeight
                    Box(Modifier.size(100.dp, 80.dp).wrapContentSize(Alignment.BottomEnd)) {
                        Box(Modifier.size(30.dp, 20.dp)) {}
                    }
                    Box(
                        Modifier.size(100.dp, 40.dp)
                            .wrapContentWidth(Alignment.End)
                            .wrapContentHeight(Alignment.Bottom)
                    ) {
                        Box(Modifier.size(25.dp, 15.dp)) {}
                    }
                }
            }
            .use { app ->
                app.settle()
                val col = app.root.collect { it.kind == LNode.COLUMN }.single()
                val topBoxes = col.children!!
                assertEquals(7, topBoxes.size)

                assertEquals(60, topBoxes[0].measuredWidth)
                assertEquals(48, topBoxes[0].measuredHeight)

                assertEquals(64, topBoxes[1].measuredWidth)
                assertEquals(40, topBoxes[1].measuredHeight)

                val req1Child = topBoxes[2].children!!.single()
                assertEquals(80, topBoxes[2].measuredWidth)
                assertEquals(60, topBoxes[2].measuredHeight)
                assertEquals(40, req1Child.measuredWidth)
                assertEquals(40, req1Child.measuredHeight)
                assertEquals(20, req1Child.x)
                assertEquals(10, req1Child.y)

                val req2Child = topBoxes[3].children!!.single()
                assertEquals(50, req2Child.measuredWidth)
                assertEquals(30, req2Child.measuredHeight)
                assertEquals(15, req2Child.x)
                assertEquals(15, req2Child.y)

                val req3Child = topBoxes[4].children!!.single()
                assertEquals(44, req3Child.measuredWidth)
                assertEquals(28, req3Child.measuredHeight)
                assertEquals(18, req3Child.x)
                assertEquals(16, req3Child.y)

                val wrapChild = topBoxes[5].children!!.single()
                assertEquals(100, topBoxes[5].measuredWidth)
                assertEquals(80, topBoxes[5].measuredHeight)
                assertEquals(30, wrapChild.measuredWidth)
                assertEquals(20, wrapChild.measuredHeight)
                assertEquals(70, wrapChild.x)
                assertEquals(60, wrapChild.y)

                val wrap1DChild = topBoxes[6].children!!.single()
                assertEquals(100, topBoxes[6].measuredWidth)
                assertEquals(40, topBoxes[6].measuredHeight)
                assertEquals(25, wrap1DChild.measuredWidth)
                assertEquals(15, wrap1DChild.measuredHeight)
                assertEquals(75, wrap1DChild.x)
                assertEquals(25, wrap1DChild.y)
            }
    }

    @Test
    fun aLiveHeightReMeasuresInPlaceAndKeepsComposeOrder() {
        var header by signal(100f)
        headless(widthDp = 300, heightDp = 400, density = 1f) {
                Column {
                    Box(
                        Modifier.padding(all = 10.dp)
                            .height { header.dp }
                            .background(0xFFFF0000.toInt())
                    )
                    Text("below")
                }
            }
            .use { app ->
                app.settle()
                val box = app.root.collect { it.background == 0xFFFF0000.toInt() }.single()
                assertEquals(120, box.measuredHeight) // padding first: outside the height
                assertEquals(120f, app.find("below").top)

                header = 40f // a collapsing header shrinking
                app.settle()
                val same = app.root.collect { it.background == 0xFFFF0000.toInt() }.single()
                assertTrue(same === box) // re-measured, not remounted
                assertEquals(60, box.measuredHeight)
                assertEquals(60f, app.find("below").top)
            }
    }

    private fun LNode.collect(predicate: (LNode) -> Boolean): List<LNode> {
        val out = ArrayList<LNode>()
        fun walk(n: LNode) {
            if (predicate(n)) out += n
            n.children?.forEach { walk(it) }
        }
        walk(this)
        return out
    }
}

@RunWith(RobolectricTestRunner::class)
class SystemThemeTest {
    @Test
    fun systemDarkThemeFollowsConfigurationChanges() {
        val seen = ArrayList<Boolean>()
        headless(widthDp = 100, heightDp = 100, density = 1f) {
                val dark = crow.ui.systemDarkTheme()
                crow.signals.renderEffect({ dark.value }) { d, _ -> seen += d }
            }
            .use { app ->
                app.settle()
                val config = android.content.res.Configuration(app.host.resources.configuration)
                config.uiMode =
                    (config.uiMode and
                        android.content.res.Configuration.UI_MODE_NIGHT_MASK.inv()) or
                        android.content.res.Configuration.UI_MODE_NIGHT_YES
                app.host.dispatchConfigurationChanged(config)
                app.settle()
                assertEquals(listOf(false, true), seen)
            }
    }
}
