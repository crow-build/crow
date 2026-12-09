package crow.genui

import crow.runtime.For
import crow.runtime.LayoutDirection
import crow.signals.SignalInspection
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.signals.subscriberCount
import crow.ui.Modifier
import crow.ui.Text
import crow.ui.fillMaxWidth
import crow.ui.node.LNode
import crow.ui.node.TextFieldNode
import crow.ui.node.TextNode
import crow.ui.test.HeadlessApp
import crow.ui.test.assertAgentReady
import crow.ui.test.headless
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(SignalInspection::class)
@RunWith(RobolectricTestRunner::class)
class GenUiSurfaceTest {
    private val catalog = GenUiStandard.catalog()

    private val kyoto =
        """
        {"v":1,"op":"meta","id":"kyoto","title":"Kyoto Weekend","fallback":"Sat: Fushimi Inari. Sun: Arashiyama."}
        {"op":"state","path":"/day","value":"sat"}
        {"op":"state","path":"/budget","value":150}
        {"op":"node","id":"root","type":"Card","props":{"title":"Kyoto Weekend","subtitle":"2-day plan"},"children":["tabs","slider","spend","cta"]}
        {"op":"node","id":"tabs","type":"Tabs","props":{"bind":"/day","tabs":[{"id":"sat","label":"Sat"},{"id":"sun","label":"Sun"}]},"children":["sat-steps","sun-steps"]}
        {"op":"node","id":"sat-steps","type":"StepList","props":{"steps":[{"title":"Fushimi Inari","subtitle":"07:30","status":"current"},{"title":"Gion walk"}]}}
        {"op":"node","id":"sun-steps","type":"StepList","props":{"steps":[{"title":"Arashiyama Bamboo","subtitle":"08:00"}]}}
        {"op":"node","id":"slider","type":"Slider","props":{"bind":"/budget","label":"Daily budget","min":50,"max":400,"step":10,"unit":"USD"}}
        {"op":"node","id":"spend","type":"Chart","props":{"kind":"horizontal_bar","title":"Spend","unit":"USD","series":[{"label":"Food","value":60},{"label":"Trains","value":30}]}}
        {"op":"node","id":"cta","type":"Button","props":{"label":"Save plan"},"on":{"click":{"action":"send_message","text":"Save my Kyoto plan","includeState":["/day","/budget"]}}}
        """
            .trimIndent()

    private val rsvp =
        """
        {"v":1,"op":"meta","id":"rsvp","title":"RSVP","fallback":"RSVP form"}
        {"op":"state","path":"/veg","value":false}
        {"op":"node","id":"root","type":"Card","props":{"title":"RSVP"},"children":["name","veg","meal","go"]}
        {"op":"node","id":"name","type":"TextInput","props":{"bind":"/name","label":"Your name","required":true}}
        {"op":"node","id":"veg","type":"Toggle","props":{"bind":"/veg","label":"Vegetarian"}}
        {"op":"node","id":"meal","type":"ChoiceGroup","props":{"bind":"/meal","label":"Meal","options":[{"value":"fish","label":"Fish"},{"value":"pasta","label":"Pasta"}]}}
        {"op":"node","id":"go","type":"Button","props":{"label":"Send RSVP"},"on":{"click":{"action":"send_message","text":"RSVP","includeState":["/name","/veg","/meal"]}}}
        """
            .trimIndent()

    private class RecordingHandler : GenUiActionHandler {
        val sent = ArrayList<Pair<String, GenUiSecurityPolicy>>()
        val tools = ArrayList<Pair<String, String>>()

        override fun onSendMessage(text: String, security: GenUiSecurityPolicy) {
            sent += text to security
        }

        override fun onCallTool(toolName: String, argumentsJson: String, security: GenUiSecurityPolicy) {
            tools += toolName to argumentsJson
        }

        override fun onOpenUrl(url: String, security: GenUiSecurityPolicy) {}
    }

    /** Renders [state] with the basic catalog, counting how many times each node mounts. */
    private fun render(
        state: GenUiStreamState,
        handler: GenUiActionHandler = RecordingHandler(),
        mounts: MutableMap<String, Int> = HashMap(),
        security: GenUiSecurityPolicy = GenUiSecurityPolicy(),
        dark: Boolean = false,
        direction: LayoutDirection = LayoutDirection.Ltr,
        heightDp: Int = 891,
    ): HeadlessApp =
        headless(heightDp = heightDp, darkTheme = dark, layoutDirection = direction) {
            GenUiSurface(
                state,
                handler,
                component = { context, child ->
                    mounts[context.node.id] = (mounts[context.node.id] ?: 0) + 1
                    BasicGenUiComponent(context, child)
                },
                fallbackContent = { text -> Text("Fallback: $text") },
                securityPolicy = security,
                modifier = Modifier.fillMaxWidth(),
                placeholder = { Text("Loading card") },
            )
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
    fun aStreamingCardMountsEachNodeOnceAsLinesArrive() {
        val state = GenUiStreamState(catalog)
        val mounts = HashMap<String, Int>()
        render(state, mounts = mounts).use { app ->
            app.settle()
            assertNotNull(app.findOrNull("Loading card"))
            val lines = kyoto.lines()
            for (i in lines.indices) {
                state.setSource(lines.take(i + 1).joinToString("\n") + "\n", isClosed = false)
                app.settle()
            }
            state.setSource(kyoto, isClosed = true)
            app.settle()
            assertNull(app.findOrNull("Loading card"))
            for (text in listOf("Kyoto Weekend", "Fushimi Inari", "Daily budget", "150 USD", "Food", "Save plan")) {
                assertNotNull(app.findOrNull(text), "missing $text")
            }
            // Only the selected tab's content mounts.
            assertNull(app.findOrNull("Arashiyama Bamboo"))
            // Each node mounted once: later lines never remount the ones already shown.
            assertEquals(
                mapOf("root" to 1, "tabs" to 1, "sat-steps" to 1, "slider" to 1, "spend" to 1, "cta" to 1),
                mounts,
            )
        }
    }

    private val everything =
        """
        {"v":1,"op":"meta","id":"all","title":"All","fallback":"x"}
        {"op":"state","path":"/q","value":"Kyoto"}
        {"op":"node","id":"root","type":"Card","props":{"title":"Trip","subtitle":"For {{/q}}"},"children":["col"]}
        {"op":"node","id":"col","type":"Column","children":["row","flow","div","text","kv","steps","chart","input","toggle","choice","chips","slider","tabs","acc","go"]}
        {"op":"node","id":"row","type":"Row","props":{"justify":"between"},"children":["metric","badge"]}
        {"op":"node","id":"metric","type":"Metric","props":{"label":"Total","value":"${'$'}420","delta":"12%","trend":"up"}}
        {"op":"node","id":"badge","type":"Badge","props":{"label":"Booked","variant":"default"}}
        {"op":"node","id":"flow","type":"Flow","children":["b1","b2"]}
        {"op":"node","id":"b1","type":"Badge","props":{"label":"Rail pass"}}
        {"op":"node","id":"b2","type":"Badge","props":{"label":"Hotel","variant":"outline"}}
        {"op":"node","id":"div","type":"Divider"}
        {"op":"node","id":"text","type":"Text","props":{"text":"Plan for {{/q}}","variant":"title"}}
        {"op":"node","id":"kv","type":"KeyValueList","props":{"items":[{"label":"Hotel","value":"${'$'}180","caption":"2 nights"}]}}
        {"op":"node","id":"steps","type":"StepList","props":{"steps":[{"title":"Book","status":"done"},{"title":"Pack","status":"error"}]}}
        {"op":"node","id":"chart","type":"Chart","props":{"kind":"donut","title":"Split","series":[{"label":"Stay","value":180},{"label":"Food","value":90}]}}
        {"op":"node","id":"input","type":"TextInput","props":{"bind":"/note","label":"Note","placeholder":"Anything else?"}}
        {"op":"node","id":"toggle","type":"Toggle","props":{"bind":"/ins","label":"Insurance","kind":"checkbox"}}
        {"op":"node","id":"choice","type":"ChoiceGroup","props":{"bind":"/room","label":"Room","options":[{"value":"tw","label":"Twin"},{"value":"db","label":"Double"}]}}
        {"op":"node","id":"chips","type":"ChoiceGroup","props":{"bind":"/tags","multiple":true,"style":"chips","options":[{"value":"food","label":"Food tour"},{"value":"art","label":"Museums"}]}}
        {"op":"node","id":"slider","type":"Slider","props":{"bind":"/n","label":"Nights","min":1,"max":7,"step":1}}
        {"op":"node","id":"tabs","type":"Tabs","props":{"bind":"/t","tabs":[{"id":"a","label":"Day one"},{"id":"b","label":"Day two"}]},"children":["t1","t2"]}
        {"op":"node","id":"t1","type":"Text","props":{"text":"Temples"}}
        {"op":"node","id":"t2","type":"Text","props":{"text":"Bamboo"}}
        {"op":"node","id":"acc","type":"Accordion","props":{"items":[{"id":"x","title":"Refunds","body":"Free until Friday."}],"defaultOpenId":"x"}}
        {"op":"node","id":"go","type":"Button","props":{"label":"Book it","variant":"primary"},"on":{"click":{"action":"call_tool","tool":"book","args":{"note":{"${'$'}bind":"/note"}}}}}
        """
            .trimIndent()

    @Test
    fun everyStandardComponentRendersAndIsReadyForAgents() {
        val state = GenUiStreamState(catalog).apply { setSource(everything, isClosed = true) }
        assertEquals(emptyList(), state.diagnostics)
        assertEquals(GenUiStandard.all.map { it.type }.toSet(), state.spec.nodes.values.map { it.type }.toSet())
        val handler = RecordingHandler()
        val mounts = HashMap<String, Int>()
        render(state, handler, mounts, heightDp = 1400).use { app ->
            app.settle()
            assertEquals(state.spec.reachableIds().toSet() - "t2", mounts.keys)
            for (text in listOf("For Kyoto", "Plan for Kyoto", "${'$'}420", "↑ 12%", "Rail pass", "2 nights", "Twin", "Museums", "Nights", "Temples", "Free until Friday.")) {
                assertNotNull(app.findOrNull(text), "missing $text")
            }
            app.assertAgentReady()
            app.tap("Book it")
            app.settle()
            assertEquals(listOf("book" to """{"note":null}"""), handler.tools)
        }
    }

    @Test
    fun childrenArrivingOutOfOrderMountInTheirPlaceOnce() {
        val header =
            listOf(
                """{"v":1,"op":"meta","id":"o","fallback":"x"}""",
                """{"op":"node","id":"root","type":"Column","children":["a","b","c"]}""",
            )
        val c = """{"op":"node","id":"c","type":"Text","props":{"text":"Third"}}"""
        val a = """{"op":"node","id":"a","type":"Text","props":{"text":"First"}}"""
        val b = """{"op":"node","id":"b","type":"Text","props":{"text":"Second"}}"""
        val state = GenUiStreamState(catalog)
        val mounts = HashMap<String, Int>()
        render(state, mounts = mounts).use { app ->
            val lines = ArrayList(header)
            for (line in listOf(c, a, b)) {
                lines += line
                state.setSource(lines.joinToString("\n") + "\n", isClosed = false)
                app.settle()
            }
            val tops = listOf("First", "Second", "Third").map { app.find(it).top }
            assertEquals(tops.sorted(), tops)
            assertEquals(mapOf("root" to 1, "a" to 1, "b" to 1, "c" to 1), mounts)
        }
    }

    @Test
    fun aTabTapWritesItsIdAndShowsThatTabOnly() {
        val state = GenUiStreamState(catalog).apply { setSource(kyoto, isClosed = true) }
        render(state).use { app ->
            app.settle()
            app.tap("Sun")
            app.settle()
            assertEquals(GenUiValue.Str("sun"), state.store.peek("/day"))
            assertNotNull(app.findOrNull("Arashiyama Bamboo"))
            assertNull(app.findOrNull("Fushimi Inari"))
        }
    }

    @Test
    fun inputsWriteStateAndTheButtonSendsIt() {
        val state = GenUiStreamState(catalog).apply { setSource(rsvp, isClosed = true) }
        val handler = RecordingHandler()
        render(state, handler).use { app ->
            app.settle()
            app.tap("Vegetarian")
            app.tap("Pasta")
            val field = app.findAll { it is TextFieldNode }.single()
            app.tap(field.centerX, field.centerY)
            app.type("Ada")
            app.settle()
            assertEquals(GenUiValue.Bool(true), state.store.peek("/veg"))
            assertEquals(GenUiValue.Str("pasta"), state.store.peek("/meal"))
            assertEquals(GenUiValue.Str("Ada"), state.store.peek("/name"))
            app.tap("Send RSVP")
            app.settle()
            assertEquals(listOf("RSVP\nname: Ada\nveg: true\nmeal: pasta"), handler.sent.map { it.first })
        }
    }

    @Test
    fun aRequiredInputLeftEmptyBlocksTheSendAndSaysSo() {
        val state = GenUiStreamState(catalog).apply { setSource(rsvp, isClosed = true) }
        val handler = RecordingHandler()
        render(state, handler).use { app ->
            app.settle()
            assertNull(app.findOrNull("Required"))
            app.tap("Send RSVP")
            app.settle()
            assertEquals(emptyList(), handler.sent)
            assertNotNull(app.findOrNull("Required"))
            app.assertAgentReady()
            val field = app.findAll { it is TextFieldNode }.single()
            app.tap(field.centerX, field.centerY)
            // Spaces aren't an answer.
            app.type("   ")
            app.settle()
            app.tap("Send RSVP")
            app.settle()
            assertEquals(emptyList(), handler.sent)
            assertNotNull(app.findOrNull("Required"))
            app.tap(field.centerX, field.centerY)
            app.type("Ada")
            app.settle()
            assertNull(app.findOrNull("Required"))
            app.tap("Send RSVP")
            app.settle()
            assertEquals(1, handler.sent.size)
        }
    }

    @Test
    fun aTaintedCardSaysWhereItCameFromAndPassesThePolicyOn() {
        val state = GenUiStreamState(catalog).apply { setSource(rsvp, isClosed = true) }
        state.store.set("/name", GenUiValue.Str("Ada"))
        val handler = RecordingHandler()
        val policy = GenUiSecurityPolicy(tainted = true, taintSources = listOf("example.com"))
        render(state, handler, security = policy).use { app ->
            app.settle()
            assertNotNull(app.findOrNull("Built from example.com"))
            app.tap("Send RSVP")
            app.settle()
            assertEquals(policy, handler.sent.single().second)
        }
        // Only the outermost card says it, once.
        val nested =
            """
            {"v":1,"op":"meta","id":"n","fallback":"x"}
            {"op":"node","id":"root","type":"Card","props":{"title":"Outer"},"children":["inner"]}
            {"op":"node","id":"inner","type":"Card","props":{"title":"Inner"}}
            """
                .trimIndent()
        render(GenUiStreamState(catalog).apply { setSource(nested, isClosed = true) }, security = policy).use { app ->
            app.settle()
            assertEquals(1, app.findAll { it is TextNode && it.text.startsWith("Built from") }.size)
        }
        GenUiStreamState(catalog).apply { setSource(rsvp, isClosed = true) }.let { trusted ->
            render(trusted).use { app ->
                app.settle()
                val provenance = app.findAll { it is TextNode && it.text.startsWith("Built from") }
                assertEquals(emptyList(), provenance)
            }
        }
    }

    @Test
    fun darkModeRecolorsInPlaceWithoutRemounting() {
        val state = GenUiStreamState(catalog).apply { setSource(kyoto, isClosed = true) }
        val mounts = HashMap<String, Int>()
        val theme = GenUiBasicTheme()
        render(state, mounts = mounts).use { app ->
            app.settle()
            assertEquals(theme.light.foreground, app.textNode("Kyoto Weekend")?.color)
            assertEquals(theme.light.muted, app.textNode("Food")?.color)
            app.setDarkTheme(true)
            app.settle()
            assertEquals(theme.dark.foreground, app.textNode("Kyoto Weekend")?.color)
            // The chart redraws in the dark colors too.
            assertEquals(theme.dark.muted, app.textNode("Food")?.color)
            assertTrue(mounts.values.all { it == 1 }, "remounted: $mounts")
        }
    }

    @Test
    fun horizontalBarsLayOutFromTheStartEdgeInRtl() {
        val state = GenUiStreamState(catalog).apply { setSource(kyoto, isClosed = true) }
        render(state, direction = LayoutDirection.Rtl).use { app ->
            app.settle()
            val label = app.find("Food")
            val value = app.find("60 USD")
            assertTrue(label.left > value.left, "label $label should sit right of value $value in RTL")
        }
    }

    @Test
    fun barsFillFromTheStartEdge() {
        assertEquals(0f to 25f, barSpan(0.25f, 100f, isRtl = false))
        assertEquals(75f to 100f, barSpan(0.25f, 100f, isRtl = true))
    }

    @Test
    fun aChartReadsAsOneSummary() {
        val state = GenUiStreamState(catalog).apply { setSource(kyoto, isClosed = true) }
        render(state).use { app ->
            app.settle()
            val summary = "Spend. Bar chart. Food: 60 USD, Trains: 30 USD"
            assertEquals(1, app.findAll { (it as LNode).contentDescription == summary }.size)
        }
    }

    @Test
    fun anUnsupportedVersionOrAnEmptyClosedStreamShowsTheFallback() {
        val future = """{"v":9,"op":"meta","id":"x","fallback":"Plain text answer"}""" + "\n"
        render(GenUiStreamState(catalog).apply { setSource(future, isClosed = false) }).use { app ->
            app.settle()
            assertNotNull(app.findOrNull("Fallback: Plain text answer"))
        }
        val empty = """{"v":1,"op":"meta","id":"x","fallback":"Nothing to show"}""" + "\n"
        val state = GenUiStreamState(catalog).apply { setSource(empty, isClosed = false) }
        render(state).use { app ->
            app.settle()
            assertNotNull(app.findOrNull("Loading card"))
            state.setSource(empty, isClosed = true)
            app.settle()
            assertNotNull(app.findOrNull("Fallback: Nothing to show"))
        }
    }

    @Test
    fun removingTheSurfaceLeavesNoSubscribers() {
        val state = GenUiStreamState(catalog).apply { setSource(kyoto, isClosed = true) }
        var shown by signal(true)
        headless {
            For(if (shown) listOf(Unit) else emptyList()) {
                GenUiSurface(
                    state,
                    RecordingHandler(),
                    component = { context, child -> BasicGenUiComponent(context, child) },
                    fallbackContent = { Text(it) },
                )
            }
        }.use { app ->
            app.settle()
            assertTrue(state.reactiveSources().any { subscriberCount(it) > 0 })
            shown = false
            app.settle()
            val leaked = state.reactiveSources().filter { subscriberCount(it) > 0 }
            assertEquals(emptyList(), leaked)
        }
    }
}
