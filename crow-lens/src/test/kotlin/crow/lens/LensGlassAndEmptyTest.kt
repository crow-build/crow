package crow.lens

import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.symbols.Symbols
import crow.symbols.rounded.Forum
import crow.ui.Column
import crow.ui.GlassStyle
import crow.ui.Shape
import crow.ui.Text
import crow.ui.node.LNode
import crow.ui.node.TextNode
import crow.ui.test.headless
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class LensGlassAndEmptyTest {

    private fun nodeWithText(root: LNode, text: String): LNode? {
        if (root is TextNode && root.text == text) return root
        for (i in 0 until root.childCount) nodeWithText(root.child(i), text)?.let {
            return it
        }
        return null
    }

    private fun buttonOf(root: LNode, label: String): LNode {
        var cur: LNode? = checkNotNull(nodeWithText(root, label)) { "no \"$label\"" }
        while (cur != null && cur.role != LNode.ROLE_BUTTON) cur = cur.parent
        return checkNotNull(cur) { "\"$label\" has no button" }
    }

    private fun glassStyleOf(node: LNode): GlassStyle? {
        val getGlass =
            LNode::class.java.declaredMethods.firstOrNull { it.name.startsWith("getGlassSurface") }
                ?: return null
        getGlass.isAccessible = true
        val surface = getGlass.invoke(node) ?: return null
        val styleField =
            surface.javaClass.declaredFields.firstOrNull { it.type == GlassStyle::class.java }
                ?: return null
        styleField.isAccessible = true
        return styleField.get(surface) as? GlassStyle
    }

    @Test
    fun theGlassAppearanceRestylesLensChromeAndControlsInPlace() {
        var appearance by signal(LensGlassAppearance.Liquid)
        var dark by signal(false)
        headless {
            LensTheme(dark = dark, glass = appearance) {
                Column {
                    Toolbar { ToolbarButton(onClick = {}) { Text("T") } }
                    Button(onClick = {}, variant = ButtonVariant.Glass, size = ButtonSize.Icon) {
                        Text("G")
                    }
                }
            }
        }
            .use { app ->
                app.settle()
                val toolbarButton = buttonOf(app.root, "T")
                val glassButton = buttonOf(app.root, "G")
                assertEquals(LensGlass.Chrome, glassStyleOf(toolbarButton))
                assertEquals(LensGlass.Control, glassStyleOf(glassButton))

                appearance = LensGlassAppearance.Frosted
                app.settle()
                assertEquals(LensGlass.Panel.copy(interactive = true), glassStyleOf(toolbarButton))
                assertEquals(LensGlass.Panel.copy(interactive = true), glassStyleOf(glassButton))

                dark = true
                app.settle()
                assertEquals(
                    LensGlass.PanelDark.copy(interactive = true),
                    glassStyleOf(glassButton),
                    "frost follows dark mode",
                )

                appearance = LensGlassAppearance.Clear
                app.settle()
                assertEquals(
                    GlassStyle.Clear.copy(interactive = true).forTheme(true),
                    glassStyleOf(toolbarButton),
                )

                appearance = LensGlassAppearance.Liquid
                app.settle()
                assertEquals(
                    LensGlass.Control.forTheme(true),
                    glassStyleOf(glassButton),
                    "back to liquid, dark fallback",
                )
            }
    }

    @Test
    fun outsideALensThemeGlassIsLiquid() {
        assertEquals(LensGlassAppearance.Liquid, Lens.glass.appearance)
        assertEquals(LensGlass.Chrome, Lens.glass.chrome)
    }

    @Test
    fun emptysActionsComeAndGoWithoutLeavingAGap() {
        var needsAction by signal(true)
        headless {
            LensTheme {
                Column {
                    Empty(
                        icon = Symbols.Rounded.Forum,
                        title = "No threads yet",
                        description = "Your conversations show up here.",
                        actions = {
                            if (needsAction) {
                                Button(
                                    onClick = {},
                                    variant = ButtonVariant.Outline,
                                    size = ButtonSize.Sm,
                                ) {
                                    Text("Add key")
                                }
                            }
                        },
                    )
                    Text("Below")
                }
            }
        }
            .use { app ->
                app.settle()
                val description = app.find("Your conversations show up here.")
                val action = app.find("Add key")
                assertTrue(
                    action.top - description.bottom >= 20f,
                    "the action sits a gap under the text",
                )
                val withAction = app.find("Below").top

                needsAction = false
                app.settle()
                assertNull(app.findOrNull("Add key"), "the action leaves with its condition")
                assertEquals(
                    description.bottom,
                    app.find("Below").top,
                    0.5f,
                    "and leaves no gap behind",
                )
                assertTrue(withAction > description.bottom)

                needsAction = true
                app.settle()
                assertNotNull(app.findOrNull("Add key"), "and comes back")
            }
    }

    @Test
    fun emptyWithoutActionsEndsAtItsDescription() {
        headless {
            LensTheme {
                Column {
                    Empty(
                        icon = Symbols.Rounded.Forum,
                        title = "Nothing",
                        description = "Nothing here.",
                    )
                    Text("Below")
                }
            }
        }
            .use { app ->
                app.settle()
                assertEquals(app.find("Nothing here.").bottom, app.find("Below").top, 0.5f)
            }
    }

    @Test
    fun iconSizesAreRoundAtTheirHeights() {
        headless {
            LensTheme {
                Column {
                    Button(onClick = {}, variant = ButtonVariant.Ghost, size = ButtonSize.IconSm) {
                        Text("S")
                    }
                    Button(onClick = {}, variant = ButtonVariant.Glass, size = ButtonSize.Icon) {
                        Text("M")
                    }
                    Button(
                        onClick = {},
                        variant = ButtonVariant.GlassProminent,
                        size = ButtonSize.IconLg,
                    ) {
                        Text("L")
                    }
                }
            }
        }
            .use { app ->
                app.settle()
                for ((label, side) in listOf("S" to 36f, "M" to 44f, "L" to 52f)) {
                    val node = buttonOf(app.root, label)
                    val b = app.findAll { it === node }.single()
                    assertEquals(side, b.right - b.left, 0.5f, "$label width")
                    assertEquals(side, b.bottom - b.top, 0.5f, "$label height")
                }
            }
    }

    @Test
    fun iconOnlyButtonsAreCirclesAndTextNeverGetsSemicircleEnds() {
        for (size in ButtonSize.entries) {
            val shape = size.shape
            if (size.name.startsWith("Icon")) {
                assertEquals(Shape.Circle, shape, "$size is icon-only")
            } else {
                val rounded = shape as? Shape.Rounded ?: error("$size is $shape")
                val corner = rounded.topStart
                // Lens's shape standard: a text button's corner is about a third of its height,
                // leaving a straight edge beside the text (half would be round ends).
                val ratio = corner / size.height.value
                assertTrue(
                    ratio in 0.30f..0.45f,
                    "$size: corner $corner of ${size.height} is $ratio of the height",
                )
                assertEquals(
                    setOf(corner),
                    setOf(rounded.topEnd, rounded.bottomEnd, rounded.bottomStart),
                    "$size: even corners",
                )
            }
        }
    }

    @Test
    fun theSegmentedControlAndBadgeHaveTextSoNoSemicircleEnds() {
        for ((name, shape, height) in
            listOf(
                Triple("segmented track", SegmentedTrackShape, 36f),
                Triple("segmented pill", SegmentedPillShape, 32f),
                Triple("badge", BadgeShape, 22f),
            )) {
            val corner = (shape as? Shape.Rounded ?: error("$name is ${'$'}shape")).topStart
            assertTrue(
                corner > 0f && corner < height / 2,
                "$name: corner ${'$'}corner of ${'$'}height",
            )
        }
        assertEquals(
            (SegmentedTrackShape as Shape.Rounded).topStart - 2f,
            (SegmentedPillShape as Shape.Rounded).topStart,
            "the pill is concentric with the track",
        )
    }
}
