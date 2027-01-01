package crow.lens

import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeProvider
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.signals.untrack
import crow.ui.Box
import crow.ui.LazyColumn
import crow.ui.Modifier
import crow.ui.Text
import crow.ui.dp
import crow.ui.node.LNode
import crow.ui.size
import crow.ui.test.HeadlessApp
import crow.ui.test.headless
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class ListRowsTest {

    private fun nodes(root: LNode, role: Int): List<LNode> = buildList {
        fun walk(n: LNode) {
            if (n.role == role) add(n)
            for (i in 0 until n.childCount) walk(n.child(i))
        }
        walk(root)
    }

    /** What a screen reader says the state of the row named [label] is. */
    private fun state(app: HeadlessApp, label: String): String? {
        val provider = app.host.accessibilityNodeProvider
        // The id of a child is only in its packed form; ids keep counting up across tests.
        val childId = AccessibilityNodeInfo::class.java.getMethod("getChildId", Int::class.java)
        val rows = ArrayList<AccessibilityNodeInfo>()
        fun walk(id: Int) {
            val info = provider.createAccessibilityNodeInfo(id) ?: return
            if (info.isClickable && label in "${info.contentDescription ?: info.text}") rows += info
            for (i in 0 until info.childCount) walk(
                ((childId.invoke(info, i) as Long) shr 32).toInt()
            )
        }
        walk(AccessibilityNodeProvider.HOST_VIEW_ID)
        return rows.single().stateDescription?.toString()
    }

    @Test
    fun aButtonAtTheEndOfARowDoesNotStretchIt() {
        val removed = mutableListOf<String>()
        headless(widthDp = 320, heightDp = 300, density = 1f) {
                LensTheme {
                    ListGroup {
                        ListRow(
                            "amazon.com",
                            trailing = {
                                Button({ removed += "amazon.com" }, size = ButtonSize.Icon) {
                                    Text("x")
                                }
                            },
                        )
                        ListRow("below", divider = false)
                    }
                }
            }
            .use { app ->
                app.settle()
                val apart = app.find("below").top - app.find("amazon.com").top
                assertTrue(apart <= 54, "one-line rows stay about 48 dp apart, were $apart")
                app.tap("x")
                assertEquals(listOf("amazon.com"), removed)
            }
    }

    @Test
    fun aListRowsSubtitleIsLive() {
        var subtitle by signal<String?>("GPT-6 Luna")
        headless(widthDp = 320, heightDp = 200, density = 1f) {
                LensTheme { ListGroup { ListRow("Model", subtitle = subtitle) } }
            }
            .use { app ->
                app.settle()
                assertNotNull(app.findOrNull("GPT-6 Luna"))
                subtitle = "Opus"
                app.settle()
                assertNull(app.findOrNull("GPT-6 Luna"))
                assertNotNull(app.findOrNull("Opus"))
                val two = app.find("Model").top
                subtitle = null
                app.settle()
                assertNull(app.findOrNull("Opus"))
                assertEquals(two + 5f, app.find("Model").top) // one line has more room around it
            }
    }

    @Test
    fun aSwitchRowIsOneSwitchNamedByItsText() {
        var on by signal(false)
        headless(widthDp = 320, heightDp = 200, density = 1f) {
                LensTheme {
                    ListGroup {
                        SwitchRow("Quiet hours", on, { on = it }, subtitle = "22:00 to 7:00")
                    }
                }
            }
            .use { app ->
                app.settle()
                val row = nodes(app.root, LNode.ROLE_SWITCH).single()
                assertTrue(row.measuredWidth > 280, "the whole row: ${row.measuredWidth}")
                app.tap("Quiet hours") // the text, not the thumb
                app.settle()
                assertTrue(on)
                app.tap(290f, 40f) // the switch itself
                app.settle()
                assertEquals(false, on)
            }
    }

    @Test
    fun aDisabledSwitchRowIgnoresTaps() {
        var on by signal(false)
        headless(widthDp = 320, heightDp = 200, density = 1f) {
                LensTheme { ListGroup { SwitchRow("Locked", on, { on = it }, enabled = false) } }
            }
            .use { app ->
                app.settle()
                app.tap("Locked")
                app.settle()
                assertEquals(false, on)
            }
    }

    @Test
    fun aSelectRowShowsItsChoiceAndPicksAnotherFromItsMenu() {
        var picked by signal(1)
        headless(widthDp = 320, heightDp = 400, density = 1f) {
                LensTheme {
                    ListGroup {
                        SelectRow(
                            "Location",
                            listOf("Allow", "Ask first", "Off"),
                            picked,
                            { picked = it },
                        )
                    }
                }
            }
            .use { app ->
                app.settle()
                assertNotNull(app.findOrNull("Ask first"))
                assertNull(app.findOrNull("Off"))
                assertEquals("Ask first", state(app, "Location"))
                app.tap("Location") // anywhere on the row
                app.settle()
                app.tap("Off")
                app.settle()
                assertEquals(2, picked)
                assertNull(app.findOrNull("Allow"), "the menu closed")
                assertEquals("Off", state(app, "Location"))
                app.tap("Location")
                app.settle()
                app.tap("Ask first") // and back to the middle one, which a switch can't do
                app.settle()
                assertEquals(1, picked)
            }
    }

    @Test
    fun aMenuTallerThanTheScreenScrolls() {
        var picked by signal(0)
        val items = List(12) { "Choice $it" }
        headless(widthDp = 320, heightDp = 300, density = 1f) {
                LensTheme { SelectRow("Which", items, picked, { picked = it }) }
            }
            .use { app ->
                app.settle()
                app.tap("Which")
                app.settle()
                app.drag(200f, 220f, 200f, 20f)
                app.settle()
                app.drag(200f, 220f, 200f, 20f)
                app.settle()
                app.tap("Choice 11")
                app.settle()
                assertEquals(11, picked)
            }
    }

    @Test
    fun aLongGroupBuildsOnlyTheRowsOnScreenAndKeepsThem() {
        var items by signal(List(200) { "Row $it" })
        val built = mutableListOf<String>()
        headless(widthDp = 320, heightDp = 400, density = 1f) {
                LensTheme {
                    LazyColumn(Modifier.size(320.dp, 400.dp)) {
                        listGroup(items, key = { it }, header = "All", footer = "The end") { name ->
                            built += untrack { name }
                            ListRow(name)
                        }
                    }
                }
            }
            .use { app ->
                app.settle()
                assertNotNull(app.findOrNull("All"))
                assertTrue(built.size in 5..30, "built ${built.size}")
                val before = built.size
                items = listOf("Row 1", "Row 2") // Row 1 is now first, Row 2 last
                app.settle()
                assertEquals(before, built.size, "kept rows aren't built again")
                assertNotNull(app.findOrNull("The end"))
                assertTrue(app.find("The end").top > app.find("Row 2").top)
            }
    }

    @Test
    fun aRadioItemsDescriptionIsPartOfItsTarget() {
        var picked by signal(0)
        headless(widthDp = 320, heightDp = 200, density = 1f) {
                LensTheme {
                    RadioGroup {
                        RadioItem(
                            picked == 0,
                            { picked = 0 },
                            "On this phone",
                            description = "Free",
                        )
                        RadioItem(picked == 1, { picked = 1 }, "Whisper", description = "Uses fal")
                    }
                }
            }
            .use { app ->
                app.settle()
                assertTrue(app.find("Uses fal").top > app.find("Whisper").top)
                app.tap("Uses fal")
                app.settle()
                assertEquals(1, picked)
            }
    }

    @Test
    fun rowsLineUpWhateverTheSizeOfTheirIcon() {
        headless(widthDp = 320, heightDp = 200, density = 1f) {
                LensTheme {
                    ListGroup {
                        ListRow("Small", leading = { Box(Modifier.size(20.dp)) {} })
                        ListRow("Tile", leading = { Box(Modifier.size(30.dp)) {} })
                    }
                }
            }
            .use { app ->
                app.settle()
                assertEquals(app.find("Tile").left, app.find("Small").left)
            }
    }
}
