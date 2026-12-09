package crow.genui

import crow.schema.JsonValue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class GenUiStreamParserTest {
    private val catalog = GenUiStandard.catalog()

    private val kyoto =
        """
        {"v":1,"op":"meta","id":"kyoto","title":"Kyoto Weekend","fallback":"Sat: Fushimi Inari. Sun: Arashiyama. Budget: ${'$'}150."}
        {"op":"state","path":"/day","value":"sat"}
        {"op":"state","path":"/budget","value":150}
        {"op":"node","id":"root","type":"Card","props":{"title":"Kyoto Weekend","subtitle":"2-day plan"},"children":["tabs","slider","cta"]}
        {"op":"node","id":"tabs","type":"Tabs","props":{"bind":"/day","tabs":[{"id":"sat","label":"Sat"},{"id":"sun","label":"Sun"}]},"children":["sat-steps","sun-steps"]}
        {"op":"node","id":"sat-steps","type":"StepList","props":{"steps":[{"title":"Fushimi Inari","subtitle":"07:30","status":"current"},{"title":"Gion walk","status":"pending"}]}}
        {"op":"node","id":"sun-steps","type":"StepList","props":{"steps":[{"title":"Arashiyama Bamboo","subtitle":"08:00"}]}}
        {"op":"node","id":"slider","type":"Slider","props":{"bind":"/budget","label":"Daily budget","min":50,"max":400,"step":10,"unit":"USD"}}
        {"op":"node","id":"cta","type":"Button","props":{"label":"Save plan"},"on":{"click":{"action":"send_message","text":"Save my Kyoto plan","includeState":["/day","/budget"]}}}
        """
            .trimIndent()

    private fun parse(text: String, catalog: GenUiCatalog? = this.catalog): GenUiStreamParser =
        GenUiStreamParser(catalog).apply {
            append(text)
            close()
        }

    @Test
    fun aWellFormedSpecParsesWithNoDiagnostics() {
        val parser = parse(kyoto)
        val spec = parser.spec
        assertEquals(emptyList(), parser.diagnostics)
        assertEquals("kyoto", spec.id)
        assertEquals("Kyoto Weekend", spec.title)
        assertTrue(spec.isRenderable)
        assertEquals(
            mapOf("/day" to GenUiValue.Str("sat"), "/budget" to GenUiValue.Num(150.0)),
            spec.initialState,
        )
        assertEquals(
            listOf("root", "tabs", "sat-steps", "sun-steps", "slider", "cta"),
            spec.reachableIds(),
        )
        assertEquals(
            GenUiAction.SendMessage("Save my Kyoto plan", listOf("/day", "/budget")),
            spec.nodes.getValue("cta").on["click"],
        )
    }

    @Test
    fun childrenMayArriveBeforeOrAfterTheirParent() {
        val parser = GenUiStreamParser(catalog)
        parser.append("""{"op":"node","id":"root","type":"Card","children":["a","b"]}""" + "\n")
        assertEquals(listOf("root"), parser.spec.reachableIds())
        val update = parser.append("""{"op":"node","id":"b","type":"Divider"}""" + "\n")
        assertEquals(setOf("b"), update.nodeIds)
        assertEquals(listOf("root", "b"), parser.spec.reachableIds())
        parser.append("""{"op":"node","id":"a","type":"Text","props":{"text":"hi"}}""" + "\n")
        assertEquals(listOf("root", "a", "b"), parser.spec.reachableIds())
    }

    @Test
    fun aBadLineIsSkippedAndNeverUndoesEarlierLines() {
        val parser =
            parse(
                """
                {"op":"node","id":"root","type":"Card","children":["a"]}
                {"op":"node","id":"a","type":"Text","props":{"text":"kept"}}
                {"op":"node","id":"a","type":"Text","props":{"text":
                not json at all
                [1,2]
                {"id":"x"}
                {"op":"explode"}
                """
                    .trimIndent()
            )
        assertEquals(JsonValue.Str("kept"), parser.spec.nodes.getValue("a").props["text"])
        assertEquals(
            listOf("invalid_json", "invalid_json", "invalid_line", "missing_op", "unknown_op"),
            parser.diagnostics.map { it.code },
        )
        assertEquals(listOf(3, 4, 5, 6, 7), parser.diagnostics.map { it.line })
    }

    @Test
    fun theCatalogDropsUnknownComponentsAndChecksProps() {
        val parser =
            parse(
                """
                {"op":"node","id":"root","type":"Card","children":["img","t","bad","extra"]}
                {"op":"node","id":"img","type":"Image","props":{"url":"https://example.com/pixel.png"}}
                {"op":"node","id":"t","type":"Text","props":{"text":"hi","color":"#ff0000"}}
                {"op":"node","id":"bad","type":"Slider","props":{"bind":"/v","label":"V","min":5,"max":1}}
                {"op":"node","id":"extra","type":"Badge","props":{"label":"New"},"children":["t"],"on":{"click":{"action":"set_state","path":"/a","value":1}}}
                """
                    .trimIndent()
            )
        assertEquals(setOf("root", "t", "extra"), parser.spec.nodes.keys)
        assertEquals(setOf("text"), parser.spec.nodes.getValue("t").props.fields.keys)
        assertEquals(emptyList(), parser.spec.nodes.getValue("extra").children)
        assertEquals(emptyMap(), parser.spec.nodes.getValue("extra").on)
        assertEquals(
            listOf(
                "unknown_component",
                "unknown_props",
                "invalid_props",
                "children_ignored",
                "unknown_event",
            ),
            parser.diagnostics.map { it.code },
        )
    }

    @Test
    fun aliasesResolveToTheirComponent() {
        val withAlias = genUiCatalog {
            component(GenUiStandard.Metric)
            alias(legacyType = "Stat", targetType = "Metric")
        }
        val parser =
            parse(
                """{"op":"node","id":"root","type":"Stat","props":{"label":"Steps","value":"9,214"}}""",
                withAlias,
            )
        assertEquals("Metric", parser.spec.nodes.getValue("root").type)
        assertEquals(emptyList(), parser.diagnostics)
    }

    @Test
    fun bindObjectsInPropsBecomeTemplatesButToolArgumentsKeepThem() {
        val parser =
            parse(
                """
                {"op":"node","id":"root","type":"Metric","props":{"label":"Budget","value":{"${'$'}bind":"/budget"}}}
                {"op":"node","id":"b","type":"Button","props":{"label":"Set"},"on":{"click":{"action":"call_tool","tool":"set_alarm","args":{"time":{"${'$'}bind":"/time"}}}}}
                """
                    .trimIndent()
            )
        assertEquals(
            JsonValue.Str("{{/budget}}"),
            parser.spec.nodes.getValue("root").props["value"],
        )
        val action = parser.spec.nodes.getValue("b").on.getValue("click") as GenUiAction.CallTool
        assertEquals(JsonValue.Obj(mapOf("\$bind" to JsonValue.Str("/time"))), action.args["time"])
    }

    @Test
    fun patchesMergePropsAndAppendChildren() {
        val parser =
            parse(
                """
                {"op":"node","id":"root","type":"Card","props":{"title":"Loading"},"children":["a"]}
                {"op":"node","id":"a","type":"Divider"}
                {"op":"node","id":"b","type":"Divider"}
                {"op":"patch","id":"root","props":{"title":"Done","subtitle":"3 items"},"appendChildren":["b","a"]}
                {"op":"patch","id":"root","props":{"padding":"huge"}}
                {"op":"patch","id":"ghost","props":{}}
                """
                    .trimIndent()
            )
        val root = parser.spec.nodes.getValue("root")
        assertEquals(JsonValue.Str("Done"), root.props["title"])
        assertEquals(JsonValue.Str("3 items"), root.props["subtitle"])
        assertNull(root.props["padding"])
        assertEquals(listOf("a", "b"), root.children)
        assertEquals(listOf("invalid_props", "unknown_node"), parser.diagnostics.map { it.code })
    }

    @Test
    fun nodeChildAndStateCapsHold() {
        val text = buildString {
            val children = (0 until 50).joinToString(",") { "\"c$it\"" }
            appendLine("""{"op":"node","id":"root","type":"Column","children":[$children]}""")
            for (i in 0 until 100) appendLine("""{"op":"node","id":"n$i","type":"Divider"}""")
            for (i in 0 until 70) appendLine("""{"op":"state","path":"/k$i","value":$i}""")
            appendLine("""{"op":"state","path":"/big","value":"${"x".repeat(3000)}"}""")
        }
        val parser = parse(text)
        assertEquals(GenUiSpec.MAX_NODES, parser.spec.nodes.size)
        assertEquals(GenUiSpec.MAX_CHILDREN, parser.spec.nodes.getValue("root").children.size)
        assertEquals(GenUiSpec.MAX_STATE_KEYS, parser.spec.initialState.size)
        val codes = parser.diagnostics.map { it.code }
        assertEquals(1, codes.count { it == "too_many_children" })
        assertEquals(21, codes.count { it == "too_many_nodes" })
        assertEquals(6, codes.count { it == "too_many_state_keys" })
        assertEquals(1, codes.count { it == "value_too_large" })
    }

    @Test
    fun anOversizedStateValueIsRejected() {
        val parser = parse("""{"op":"state","path":"/big","value":"${"é".repeat(1100)}"}""")
        assertEquals(emptyMap(), parser.spec.initialState)
        assertEquals(listOf("value_too_large"), parser.diagnostics.map { it.code })
    }

    @Test
    fun parsingStopsAtTheByteBudget() {
        val text = buildString {
            appendLine("""{"op":"node","id":"root","type":"Column","children":["a"]}""")
            var i = 0
            while (length < GenUiSpec.MAX_BYTES + 200) {
                appendLine("""{"op":"state","path":"/p${i % 60}","value":"${"x".repeat(100)}"}""")
                i++
            }
            appendLine("""{"op":"node","id":"a","type":"Divider"}""")
        }
        val parser = parse(text)
        assertTrue(parser.isTruncated)
        assertFalse("a" in parser.spec.nodes)
        assertEquals("truncated", parser.diagnostics.last().code)
    }

    @Test
    fun anUnsupportedVersionStopsParsingAndKeepsTheFallback() {
        val parser =
            parse(
                """
                {"v":2,"op":"meta","fallback":"Plain answer"}
                {"op":"node","id":"root","type":"Card"}
                """
                    .trimIndent()
            )
        assertTrue(parser.isUnsupportedVersion)
        assertFalse(parser.spec.isRenderable)
        assertEquals(2, parser.spec.version)
        assertEquals("Plain answer", parser.spec.fallback)
        assertEquals(emptyMap(), parser.spec.nodes)
    }

    @Test
    fun metaIsCheckedAndClamped() {
        val parser =
            parse(
                """
                {"v":1,"op":"meta","title":"${"t".repeat(200)}","id":"has spaces","root":"top","fallback":"${"f".repeat(2500)}"}
                {"v":1,"op":"meta","fallback":"second"}
                """
                    .trimIndent()
            )
        assertEquals(GenUiSpec.MAX_TITLE, parser.spec.title?.length)
        assertEquals(GenUiSpec.MAX_FALLBACK, parser.spec.fallback.length)
        assertEquals("top", parser.spec.rootId)
        assertNull(parser.spec.id)
        assertEquals(listOf("invalid_id", "duplicate_meta"), parser.diagnostics.map { it.code })
    }

    @Test
    fun snapshotsParseOnOneLineOrPrettyPrinted() {
        val spec = parse(kyoto).spec
        val oneLine = spec.toSnapshotJson()
        assertEquals(spec, parse(oneLine).spec)
        val pretty =
            oneLine
                .replace("{\"v\"", "{\n  \"v\"")
                .replace(",\"nodes\":", ",\n  \"nodes\":")
                .removeSuffix("}") + "\n}"
        val prettyParser = GenUiStreamParser(catalog)
        prettyParser.append(pretty)
        assertFalse(prettyParser.spec.isRenderable)
        prettyParser.close()
        assertEquals(spec, prettyParser.spec)
        assertEquals(emptyList(), prettyParser.diagnostics)
        assertEquals(spec, GenUiSpec.fromSnapshotJson(oneLine, catalog).getOrThrow())
    }

    @Test
    fun setSourceParsesOnlyWhatWasAddedAndStartsOverOnAnEdit() {
        val parser = GenUiStreamParser(catalog)
        val lines = kyoto.lines()
        val first =
            parser.setSource(lines.take(4).joinToString("\n", postfix = "\n"), isClosed = false)
        assertEquals(setOf("root"), first.nodeIds)
        assertEquals(setOf("/day", "/budget"), first.statePaths)
        assertTrue(first.metaChanged)
        val second =
            parser.setSource(lines.take(5).joinToString("\n", postfix = "\n"), isClosed = false)
        assertEquals(setOf("tabs"), second.nodeIds)
        assertFalse(second.reset)
        assertTrue(
            parser
                .setSource(lines.take(5).joinToString("\n", postfix = "\n"), isClosed = false)
                .isEmpty
        )

        val edited =
            parser.setSource(
                lines[0] + "\n" + """{"op":"node","id":"root","type":"Divider"}""",
                isClosed = true,
            )
        assertTrue(edited.reset)
        assertEquals(setOf("root"), parser.spec.nodes.keys)
        assertEquals("Divider", parser.spec.nodes.getValue("root").type)

        val reopened =
            parser.setSource(
                lines[0] + "\n" + """{"op":"node","id":"root","type":"Divider"}""" + "\n",
                isClosed = false,
            )
        assertTrue(reopened.reset)
    }

    @Test
    fun withoutACatalogNodesAreKeptAsWritten() {
        val parser =
            parse("""{"op":"node","id":"root","type":"Anything","props":{"x":1}}""", catalog = null)
        assertEquals("Anything", parser.spec.nodes.getValue("root").type)
        assertEquals(emptyList(), parser.diagnostics)
    }
}
