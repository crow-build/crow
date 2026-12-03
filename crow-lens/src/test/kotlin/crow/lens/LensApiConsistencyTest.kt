package crow.lens

import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.style.Interaction
import crow.symbols.Symbols
import crow.symbols.rounded.Delete
import crow.symbols.rounded.Share
import crow.symbols.rounded.Star
import crow.ui.AnchorRef
import crow.ui.Box
import crow.ui.Column
import crow.ui.Modifier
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
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class LensApiConsistencyTest {

    private fun collectNodes(root: LNode, pred: (LNode) -> Boolean): List<LNode> {
        val out = ArrayList<LNode>()
        fun walk(n: LNode) {
            if (pred(n)) out += n
            for (i in 0 until n.childCount) walk(n.child(i))
        }
        walk(root)
        return out
    }

    private fun findNodeWithText(root: LNode, text: String): LNode? =
        collectNodes(root) { it is TextNode && it.text == text }.firstOrNull()

    private fun buttonAncestor(node: LNode): LNode {
        var cur: LNode? = node
        while (cur != null) {
            if (cur.role == LNode.ROLE_BUTTON) return cur
            cur = cur.parent
        }
        error("No ROLE_BUTTON ancestor found")
    }

    private fun glassStyleOf(node: LNode): crow.ui.GlassStyle? {
        val getGlass =
            LNode::class.java.declaredMethods.firstOrNull { it.name.startsWith("getGlassSurface") }
                ?: return null
        getGlass.isAccessible = true
        val surface = getGlass.invoke(node) ?: return null
        val styleField =
            surface.javaClass.declaredFields.firstOrNull {
                it.type == crow.ui.GlassStyle::class.java
            } ?: return null
        styleField.isAccessible = true
        return styleField.get(surface) as? crow.ui.GlassStyle
    }

    @Test
    fun menuItemSupportsModifierEnabledDestructiveInteractionAndLiveText() {
        val anchorRef = AnchorRef()
        var open by signal(true)
        var enabled by signal(true)
        var destructive by signal(false)
        var label by signal("Share")
        var clicks = 0
        var disabledDestructiveClicks = 0
        val liveInteraction = Interaction()
        val disabledDestructiveInteraction = Interaction()

        headless(widthDp = 360, heightDp = 640, density = 1f) {
                LensTheme {
                    Box(Modifier.fillMaxSize().padding(16.dp)) {
                        Box(Modifier.size(40.dp).anchor(anchorRef))
                        Menu(open = open, anchor = anchorRef, onDismissRequest = { open = false }) {
                            MenuItem(
                                label = label,
                                onClick = { clicks++ },
                                icon = Symbols.Rounded.Share,
                                destructive = destructive,
                                modifier = Modifier.height(56.dp),
                                enabled = enabled,
                                interaction = liveInteraction,
                            )
                            MenuItem(
                                label = "Delete",
                                onClick = { disabledDestructiveClicks++ },
                                icon = Symbols.Rounded.Delete,
                                destructive = true,
                                enabled = false,
                                interaction = disabledDestructiveInteraction,
                            )
                        }
                    }
                }
            }
            .use { app ->
                app.settle()
                val shareText = checkNotNull(findNodeWithText(app.root, "Share"))
                val shareBtn = buttonAncestor(shareText)
                assertTrue(shareBtn.isEnabled, "Enabled MenuItem must report isEnabled=true")
                assertEquals(
                    56f,
                    shareBtn.measuredHeight.toFloat(),
                    1f,
                    "MenuItem must apply caller modifier",
                )
                assertEquals(
                    1f,
                    shareBtn.layerProperties()[0],
                    0.01f,
                    "Enabled MenuItem alpha must be 1.0",
                )

                // Press indication populates background on Interaction.PRESSED.
                liveInteraction.set(Interaction.PRESSED, true)
                app.settle()
                assertTrue(
                    shareBtn.background != 0,
                    "Pressed MenuItem must show press fill indication",
                )
                liveInteraction.set(Interaction.PRESSED, false)
                app.settle()

                // Click works while enabled.
                app.tap("Share")
                app.settle()
                assertEquals(1, clicks)

                // Disabled destructive MenuItem: not clickable, disabled semantics, red dimmed via
                // 0.38f alpha.
                val deleteText = checkNotNull(findNodeWithText(app.root, "Delete")) as TextNode
                val deleteBtn = buttonAncestor(deleteText)
                assertFalse(
                    deleteBtn.isEnabled,
                    "Disabled MenuItem must expose disabled TalkBack state",
                )
                assertTrue(disabledDestructiveInteraction.has(Interaction.DISABLED))
                assertEquals(
                    0.38f,
                    deleteBtn.layerProperties()[0],
                    0.02f,
                    "Disabled MenuItem must use Button's 0.38f alpha",
                )
                assertEquals(
                    Lens.colors.red,
                    deleteText.color,
                    "Destructive MenuItem keeps red hue dimmed by disabled alpha",
                )
                app.tap("Delete")
                app.settle()
                assertEquals(0, disabledDestructiveClicks, "Disabled MenuItem must ignore clicks")

                // Live updates: text, destructive, and enabled.
                label = "Export"
                destructive = true
                enabled = false
                app.settle()
                assertNotNull(app.findOrNull("Export"), "MenuItem text must update live")
                assertFalse(shareBtn.isEnabled, "MenuItem enabled must update live")
                assertEquals(0.38f, shareBtn.layerProperties()[0], 0.02f)
                assertEquals(
                    Lens.colors.red,
                    (findNodeWithText(app.root, "Export") as TextNode).color,
                )
                app.tap("Export")
                app.settle()
                assertEquals(1, clicks, "MenuItem must ignore clicks once disabled live")
            }
    }

    @Test
    fun toolbarButtonSupportsEnabledInteractionAndDisablesGlassInteractivity() {
        var enabled by signal(true)
        var clicks = 0
        val interaction = Interaction()

        headless(widthDp = 320, heightDp = 120, density = 1f) {
                LensTheme {
                    Toolbar(Modifier.padding(16.dp)) {
                        ToolbarButton(
                            onClick = { clicks++ },
                            enabled = enabled,
                            interaction = interaction,
                        ) {
                            Text("Add")
                        }
                    }
                }
            }
            .use { app ->
                app.settle()
                val btn = buttonAncestor(checkNotNull(findNodeWithText(app.root, "Add")))
                assertTrue(btn.isEnabled)
                assertEquals(1f, btn.layerProperties()[0], 0.01f)

                app.tap("Add")
                app.settle()
                assertEquals(1, clicks)

                enabled = false
                app.settle()
                assertFalse(
                    btn.isEnabled,
                    "Disabled ToolbarButton must expose disabled TalkBack state",
                )
                assertTrue(interaction.has(Interaction.DISABLED))
                assertEquals(
                    0.38f,
                    btn.layerProperties()[0],
                    0.02f,
                    "Disabled ToolbarButton must use 0.38f alpha",
                )
                assertFalse(
                    glassStyleOf(btn)?.interactive == true,
                    "Disabled ToolbarButton must disable glass interactivity",
                )
                app.tap("Add")
                app.settle()
                assertEquals(1, clicks, "Disabled ToolbarButton must ignore clicks")
            }
    }

    @Test
    fun controlsAcceptCallerOwnedInteractionParameter() {
        var enabled by signal(true)
        var checked by signal(false)
        var stepVal by signal(2)
        val query = signal("")
        val switchInteraction = Interaction()
        val checkboxInteraction = Interaction()
        val radioInteraction = Interaction()
        val stepperInteraction = Interaction()
        val searchInteraction = Interaction()

        headless(widthDp = 360, heightDp = 480, density = 1f) {
                LensTheme {
                    Column(Modifier.fillMaxWidth().padding(16.dp)) {
                        Switch(
                            checked = checked,
                            onCheckedChange = { checked = it },
                            enabled = enabled,
                            interaction = switchInteraction,
                        )
                        Checkbox(
                            checked = checked,
                            onCheckedChange = { checked = it },
                            enabled = enabled,
                            interaction = checkboxInteraction,
                        )
                        RadioItem(
                            selected = checked,
                            onClick = { checked = !checked },
                            enabled = enabled,
                            interaction = radioInteraction,
                        )
                        Stepper(
                            value = stepVal,
                            onValueChange = { stepVal = it },
                            enabled = enabled,
                            interaction = stepperInteraction,
                        )
                        SearchField(
                            value = query,
                            enabled = enabled,
                            interaction = searchInteraction,
                        )
                    }
                }
            }
            .use { app ->
                app.settle()
                assertFalse(switchInteraction.has(Interaction.DISABLED))
                assertFalse(checkboxInteraction.has(Interaction.DISABLED))
                assertFalse(radioInteraction.has(Interaction.DISABLED))
                assertFalse(stepperInteraction.has(Interaction.DISABLED))
                assertFalse(searchInteraction.has(Interaction.DISABLED))

                enabled = false
                app.settle()
                assertTrue(
                    switchInteraction.has(Interaction.DISABLED),
                    "Switch interaction must track DISABLED",
                )
                assertTrue(
                    checkboxInteraction.has(Interaction.DISABLED),
                    "Checkbox interaction must track DISABLED",
                )
                assertTrue(
                    radioInteraction.has(Interaction.DISABLED),
                    "RadioItem interaction must track DISABLED",
                )
                assertTrue(
                    stepperInteraction.has(Interaction.DISABLED),
                    "Stepper interaction must track DISABLED",
                )
                assertTrue(
                    searchInteraction.has(Interaction.DISABLED),
                    "SearchField interaction must track DISABLED",
                )
            }
    }

    @Test
    fun liveValueParametersUpdateInPlace() {
        var toolbarText by signal("V1")
        var cardTitle by signal("Card A")
        var cardDesc by signal("Desc A")
        var badgeText by signal("1")
        var rowTitle by signal("Row A")
        var tileColor by signal(0xFF2563EB.toInt())
        var navTitle by signal("Inbox")
        var accTitle by signal("FAQ 1")
        var tabLabel by signal("Tab 1")

        headless(widthDp = 360, heightDp = 640, density = 1f) {
                LensTheme {
                    Column(Modifier.fillMaxSize()) {
                        NavigationBar(title = navTitle, largeTitle = false)
                        Toolbar { ToolbarTitle(toolbarText) }
                        Card {
                            CardTitle(cardTitle)
                            CardDescription(cardDesc)
                            Badge(badgeText)
                        }
                        ListGroup {
                            ListRow(
                                title = rowTitle,
                                leading = { IconTile(Symbols.Rounded.Star, tileColor) },
                            )
                        }
                        Accordion {
                            AccordionItem(title = accTitle) { Text("Body") }
                        }
                        Tabs(defaultValue = "t1") {
                            TabList { TabTrigger(value = "t1", label = tabLabel) }
                        }
                    }
                }
            }
            .use { app ->
                app.settle()
                assertNotNull(app.findOrNull("V1"))
                assertNotNull(app.findOrNull("Card A"))
                assertNotNull(app.findOrNull("Desc A"))
                assertNotNull(app.findOrNull("1"))
                assertNotNull(app.findOrNull("Row A"))
                assertNotNull(app.findOrNull("Inbox"))
                assertNotNull(app.findOrNull("FAQ 1"))
                assertNotNull(app.findOrNull("Tab 1"))

                toolbarText = "V2"
                cardTitle = "Card B"
                cardDesc = "Desc B"
                badgeText = "99"
                rowTitle = "Row B"
                tileColor = 0xFF15803D.toInt()
                navTitle = "Archive"
                accTitle = "FAQ 2"
                tabLabel = "Tab 2"
                app.settle()

                assertNotNull(app.findOrNull("V2"))
                assertNotNull(app.findOrNull("Card B"))
                assertNotNull(app.findOrNull("Desc B"))
                assertNotNull(app.findOrNull("99"))
                assertNotNull(app.findOrNull("Row B"))
                assertNotNull(app.findOrNull("Archive"))
                assertNotNull(app.findOrNull("FAQ 2"))
                assertNotNull(app.findOrNull("Tab 2"))
                assertTrue(
                    collectNodes(app.root) { it.background == 0xFF15803D.toInt() }.isNotEmpty(),
                    "IconTile color must update live",
                )
            }
    }
}
