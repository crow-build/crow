package crow.lens.agent

import crow.genui.GenUiActionHandler
import crow.genui.GenUiSecurityPolicy
import crow.genui.GenUiStandard
import crow.genui.GenUiStateRegistry
import crow.genui.GenUiValue
import crow.lens.Lens
import crow.lens.LensTheme
import crow.runtime.For
import crow.runtime.LayoutDirection
import crow.signals.SignalInspection
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.signals.subscriberCount
import crow.ui.Modifier
import crow.ui.fillMaxWidth
import crow.ui.node.TextFieldNode
import crow.ui.node.TextNode
import crow.ui.padding
import crow.ui.dp
import crow.ui.test.HeadlessApp
import crow.ui.test.assertAgentReady
import crow.ui.test.headless
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@OptIn(SignalInspection::class)
@RunWith(RobolectricTestRunner::class)
class LensGenUiTest {
    private class RecordingHandler : GenUiActionHandler {
        val sent = ArrayList<String>()
        val tools = ArrayList<Pair<String, String>>()

        override fun onSendMessage(text: String, security: GenUiSecurityPolicy) {
            sent += text
        }

        override fun onCallTool(toolName: String, argumentsJson: String, security: GenUiSecurityPolicy) {
            tools += toolName to argumentsJson
        }

        override fun onOpenUrl(url: String, security: GenUiSecurityPolicy) {}
    }

    private val rsvp =
        """
        {"v":1,"op":"meta","id":"rsvp","title":"RSVP","fallback":"RSVP form"}
        {"op":"state","path":"/veg","value":false}
        {"op":"node","id":"root","type":"Card","props":{"title":"Dinner RSVP"},"children":["name","veg","meal","go"]}
        {"op":"node","id":"name","type":"TextInput","props":{"bind":"/name","label":"Your name","required":true}}
        {"op":"node","id":"veg","type":"Toggle","props":{"bind":"/veg","label":"Vegetarian"}}
        {"op":"node","id":"meal","type":"ChoiceGroup","props":{"bind":"/meal","label":"Meal","options":[{"value":"fish","label":"Fish"},{"value":"pasta","label":"Pasta"}]}}
        {"op":"node","id":"go","type":"Button","props":{"label":"Send RSVP","icon":"send"},"on":{"click":{"action":"send_message","text":"RSVP","includeState":["/name","/veg","/meal"]}}}
        """
            .trimIndent()

    private val everything =
        """
        {"v":1,"op":"meta","id":"all","title":"All","fallback":"x"}
        {"op":"state","path":"/q","value":"Kyoto"}
        {"op":"node","id":"root","type":"Card","props":{"title":"Trip","subtitle":"For {{/q}}"},"children":["col"]}
        {"op":"node","id":"col","type":"Column","children":["row","flow","div","text","kv","steps","chart","input","toggle","choice","chips","seg","slider","tabs","acc","go"]}
        {"op":"node","id":"row","type":"Row","props":{"justify":"between"},"children":["metric","badge"]}
        {"op":"node","id":"metric","type":"Metric","props":{"label":"Total","value":"${'$'}420","delta":"12%","trend":"up"}}
        {"op":"node","id":"badge","type":"Badge","props":{"label":"Booked","variant":"default"}}
        {"op":"node","id":"flow","type":"Flow","children":["b1","b2"]}
        {"op":"node","id":"b1","type":"Badge","props":{"label":"Rail pass"}}
        {"op":"node","id":"b2","type":"Badge","props":{"label":"Hotel","variant":"outline"}}
        {"op":"node","id":"div","type":"Divider"}
        {"op":"node","id":"text","type":"Text","props":{"text":"Plan for {{/q}}","variant":"title"}}
        {"op":"node","id":"kv","type":"KeyValueList","props":{"items":[{"label":"Hotel","value":"${'$'}180","caption":"2 nights"}]}}
        {"op":"node","id":"steps","type":"StepList","props":{"steps":[{"title":"Book","status":"done"},{"title":"Pack","status":"current"}]}}
        {"op":"node","id":"chart","type":"Chart","props":{"kind":"bar","title":"Split","series":[{"label":"Stay","value":180},{"label":"Food","value":90}]}}
        {"op":"node","id":"input","type":"TextInput","props":{"bind":"/note","label":"Note","placeholder":"Anything else?","multiline":true}}
        {"op":"node","id":"toggle","type":"Toggle","props":{"bind":"/ins","label":"Insurance","kind":"checkbox"}}
        {"op":"node","id":"choice","type":"ChoiceGroup","props":{"bind":"/room","label":"Room","options":[{"value":"tw","label":"Twin"},{"value":"db","label":"Double"}]}}
        {"op":"node","id":"chips","type":"ChoiceGroup","props":{"bind":"/tags","multiple":true,"style":"chips","options":[{"value":"food","label":"Food tour"},{"value":"art","label":"Museums"}]}}
        {"op":"node","id":"seg","type":"ChoiceGroup","props":{"bind":"/pace","style":"segmented","options":[{"value":"slow","label":"Slow"},{"value":"fast","label":"Fast"}]}}
        {"op":"node","id":"slider","type":"Slider","props":{"bind":"/n","label":"Nights","min":1,"max":7,"step":1}}
        {"op":"node","id":"tabs","type":"Tabs","props":{"bind":"/t","tabs":[{"id":"a","label":"Day one"},{"id":"b","label":"Day two"}]},"children":["t1","t2"]}
        {"op":"node","id":"t1","type":"Text","props":{"text":"Temples"}}
        {"op":"node","id":"t2","type":"Text","props":{"text":"Bamboo"}}
        {"op":"node","id":"acc","type":"Accordion","props":{"items":[{"id":"x","title":"Refunds","body":"Free until Friday."}],"defaultOpenId":"x"}}
        {"op":"node","id":"go","type":"Button","props":{"label":"Book it","icon":"check"},"on":{"click":{"action":"call_tool","tool":"book","args":{"note":{"${'$'}bind":"/note"}}}}}
        """
            .trimIndent()

    private fun fence(spec: String) = "```crow-ui\n$spec\n```\n"

    private fun cards(handler: GenUiActionHandler, security: GenUiSecurityPolicy = GenUiSecurityPolicy()) =
        LensGenUiCards(GenUiStateRegistry(GenUiStandard.catalog()), handler, security)

    /** Taps the control TalkBack names [name] (a switch beside its label). */
    private fun HeadlessApp.tapNamed(name: String) {
        val target = findAll { it.contentDescription == name }.single()
        tap(target.centerX, target.centerY)
    }

    private fun HeadlessApp.textNode(text: String): TextNode? {
        var found: TextNode? = null
        findAll { node ->
            if (found == null && node is TextNode && node.text.toString() == text) found = node
            false
        }
        return found
    }

    @Test
    fun aCardStreamsBetweenMarkdownParagraphsAndKeepsItsStateWhenItsFenceCloses() {
        val handler = RecordingHandler()
        val cards = cards(handler)
        val full = "Here is the form.\n\n" + fence(rsvp) + "\nReply when you're ready."
        var text by signal("")
        var streaming by signal(true)
        headless(heightDp = 1200) {
            LensTheme(dark = false) {
                AgentMarkdown(text, streaming, Modifier.fillMaxWidth().padding(16.dp), genUi = cards)
            }
        }.use { app ->
            // Stream up to the button line: the card shows what has arrived, and the toggle works.
            val cut = full.indexOf("{\"op\":\"node\",\"id\":\"go\"")
            var at = 0
            while (at < cut) {
                at = minOf(cut, at + 17)
                text = full.substring(0, at)
                // The placeholder pulses until the first node arrives, so step frames, not settle.
                app.frames(3)
            }
            app.settle()
            assertNotNull(app.findOrNull("Here is the form."))
            assertNotNull(app.findOrNull("Dinner RSVP"))
            assertNull(app.findOrNull("Send RSVP"))
            app.tapNamed("Vegetarian")
            app.settle()
            text = full
            streaming = false
            app.settle()
            assertNotNull(app.findOrNull("Reply when you're ready."))
            assertNotNull(app.findOrNull("Send RSVP"))
            // The fence's block committed and its slot remounted, but the card kept its state.
            val edits = cards.registry.edits().values.single()
            assertEquals(GenUiValue.Bool(true), edits["/veg"])
            assertNotNull(app.findOrNull("Pasta"))
            app.tap("Pasta")
            val field = app.findAll { it is TextFieldNode }.single()
            app.tap(field.centerX, field.centerY)
            app.type("Ada")
            app.settle()
            app.tap("Send RSVP")
            app.settle()
            assertEquals(listOf("RSVP\nname: Ada\nveg: true\nmeal: pasta"), handler.sent)
        }
    }

    @Test
    fun everyStandardComponentDrawsInLensAndIsReadyForAgents() {
        val handler = RecordingHandler()
        val cards = cards(handler)
        headless(heightDp = 1800) {
            LensTheme(dark = false) {
                AgentMarkdown(fence(everything), false, Modifier.fillMaxWidth().padding(16.dp), genUi = cards)
            }
        }.use { app ->
            app.settle()
            for (text in listOf("For Kyoto", "Plan for Kyoto", "${'$'}420", "↑ 12%", "Rail pass", "2 nights", "Twin", "Museums", "Fast", "Nights", "Temples", "Free until Friday.")) {
                assertNotNull(app.findOrNull(text), "missing $text")
            }
            assertNull(app.findOrNull("Bamboo"))
            app.assertAgentReady()
            // The segmented control shows its first option without making it the person's answer.
            assertTrue(cards.registry.edits().isEmpty(), "nothing the person did yet: ${'$'}{cards.registry.edits()}")
            app.tap("Day two")
            app.settle()
            assertNotNull(app.findOrNull("Bamboo"))
            app.tap("Book it")
            app.settle()
            assertEquals(listOf("book" to """{"note":null}"""), handler.tools)
        }
    }

    @Test
    fun aSetStateButtonMovesTheTabRailToo() {
        val spec =
            """
            {"v":1,"op":"meta","id":"t","fallback":"x"}
            {"op":"node","id":"root","type":"Card","children":["tabs","jump"]}
            {"op":"node","id":"tabs","type":"Tabs","props":{"bind":"/t","tabs":[{"id":"a","label":"Day one"},{"id":"b","label":"Day two"}]},"children":["t1","t2"]}
            {"op":"node","id":"t1","type":"Text","props":{"text":"Temples"}}
            {"op":"node","id":"t2","type":"Text","props":{"text":"Bamboo"}}
            {"op":"node","id":"jump","type":"Button","props":{"label":"Jump"},"on":{"click":{"action":"set_state","path":"/t","value":"b"}}}
            """
                .trimIndent()
        headless {
            LensTheme(dark = false) {
                AgentMarkdown(fence(spec), false, Modifier.fillMaxWidth(), genUi = cards(RecordingHandler()))
            }
        }.use { app ->
            app.settle()
            val first = assertNotNull(app.textNode("Temples"))
            app.tap("Jump")
            app.settle()
            assertNotNull(app.findOrNull("Bamboo"))
            val lines = app.dump().lines()
            val selectedTab = lines.indexOfFirst { "role=tab" in it && "selected" in it }
            assertTrue(selectedTab >= 0 && "Day two" in lines[selectedTab + 1], "the rail shows Day two:\n" + lines.joinToString("\n"))
            assertNull(app.findOrNull("Temples"))
            app.tap("Day one")
            app.settle()
            assertNull(app.findOrNull("Bamboo"))
            assertTrue(first === app.textNode("Temples"), "switching back rebuilt the tab body")
        }
    }

    @Test
    fun everyStandardIconHasASymbol() {
        assertEquals(emptyList(), GenUiStandard.ICONS.filter { lensSymbol(it) == null })
    }

    @Test
    fun darkModeRecolorsTheCard() {
        var dark by signal(false)
        val seen = ArrayList<Int>()
        headless {
            LensTheme(dark = dark) {
                crow.signals.renderEffect({ Lens.colors.foreground }) { color, _ -> seen += color }
                AgentMarkdown(fence(rsvp), false, Modifier.fillMaxWidth(), genUi = cards(RecordingHandler()))
            }
        }.use { app ->
            app.settle()
            assertEquals(seen.last(), app.textNode("Dinner RSVP")?.color)
            dark = true
            app.settle()
            assertEquals(2, seen.toSet().size, "the theme's foreground changed")
            assertEquals(seen.last(), app.textNode("Dinner RSVP")?.color)
        }
    }

    @Test
    fun aPersianCardLaysOutRightToLeft() {
        val persian =
            """
            {"v":1,"op":"meta","id":"fa","fallback":"x"}
            {"op":"node","id":"root","type":"Card","props":{"title":"برنامهٔ سفر"},"children":["kv"]}
            {"op":"node","id":"kv","type":"KeyValueList","props":{"items":[{"label":"هتل","value":"۱۸۰ دلار"}]}}
            """
                .trimIndent()
        headless(layoutDirection = LayoutDirection.Rtl) {
            LensTheme(dark = false) {
                AgentMarkdown(fence(persian), false, Modifier.fillMaxWidth().padding(16.dp), genUi = cards(RecordingHandler()))
            }
        }.use { app ->
            app.settle()
            val label = app.find("هتل")
            val value = app.find("۱۸۰ دلار")
            assertTrue(label.left > value.left, "label $label should sit right of value $value")
            val title = app.find("برنامهٔ سفر")
            assertTrue(title.right > 300f, "the title starts at the right edge: $title")
        }
    }

    @Test
    fun aTaintedCardSaysWhereItCameFrom() {
        assertEquals(listOf("web:example.com"), GenUiSecurityPolicy(true, listOf("web:example.com")).sourceNames)
        val policy =
            GenUiSecurityPolicy(
                tainted = true,
                taintSources = listOf("notification:com.whatsapp"),
                sourceNames = listOf("a WhatsApp notification"),
            )
        headless {
            LensTheme(dark = false) {
                AgentMarkdown(fence(rsvp), false, Modifier.fillMaxWidth(), genUi = cards(RecordingHandler(), policy))
            }
        }.use { app ->
            app.settle()
            assertNotNull(app.findOrNull("Built from a WhatsApp notification"))
        }
    }

    @Test
    fun aCardFromANewerSpecShowsItsFallbackAndSource() {
        val future = """{"v":9,"op":"meta","id":"x","fallback":"Plain answer"}"""
        headless {
            LensTheme(dark = false) {
                AgentMarkdown(fence(future) + "\nAfter.", false, Modifier.fillMaxWidth(), genUi = cards(RecordingHandler()))
            }
        }.use { app ->
            app.settle()
            assertNotNull(app.findOrNull("Plain answer"))
            assertNotNull(app.findOrNull("View source"))
            assertNotNull(app.findOrNull("After."))
        }
    }

    @Test
    fun otherFencesStayCodeBlocks() {
        headless {
            LensTheme(dark = false) {
                AgentMarkdown("```kotlin\nval x = 1\n```\n", false, Modifier.fillMaxWidth(), genUi = cards(RecordingHandler()))
            }
        }.use { app ->
            app.settle()
            assertNotNull(app.findOrNull("val x = 1"))
        }
    }

    @Test
    fun removingTheReplyLeavesNoSubscribers() {
        val cards = cards(RecordingHandler())
        var shown by signal(true)
        headless {
            LensTheme(dark = false) {
                For(if (shown) listOf(Unit) else emptyList()) {
                    AgentMarkdown(fence(rsvp), false, Modifier.fillMaxWidth(), genUi = cards)
                }
            }
        }.use { app ->
            app.settle()
            app.tapNamed("Vegetarian")
            app.settle()
            val state = cards.registry.state(cards.registry.edits().keys.single())
            val reads = listOf(state.header) + listOf("root", "name", "veg", "meal", "go").map { state.node(it) }
            assertTrue(reads.all { subscriberCount(it) > 0 }, "mounted card reads its nodes")
            shown = false
            app.settle()
            assertEquals(emptyList(), reads.filter { subscriberCount(it) > 0 })
        }
    }
}
