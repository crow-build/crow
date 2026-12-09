package crow.genui

import crow.schema.JsonParser
import crow.schema.JsonValue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class GenUiSpecTest {
    private fun node(id: String, vararg children: String) =
        GenUiNode(id, "Column", children = children.toList())

    private fun spec(vararg nodes: GenUiNode) =
        GenUiSpec(fallback = "", nodes = nodes.associateBy { it.id })

    @Test
    fun reachableIdsVisitEachNodeOnceAndStopAtCycles() {
        val cyclic = spec(node("root", "a"), node("a", "b"), node("b", "root", "a", "c"), node("c"))
        assertEquals(listOf("root", "a", "b", "c"), cyclic.reachableIds())

        val shared = spec(node("root", "a", "b"), node("a", "c"), node("b", "c"), node("c"))
        assertEquals(listOf("root", "a", "c", "b"), shared.reachableIds())

        val missing = spec(node("root", "ghost", "a"), node("a"))
        assertEquals(listOf("root", "a"), missing.reachableIds())
    }

    @Test
    fun reachableIdsStopAtMaxDepth() {
        val chain = (1..15).map { i -> node("n$i", "n${i + 1}") } + node("root", "n1")
        val ids = spec(*chain.toTypedArray()).reachableIds()
        assertEquals(GenUiSpec.MAX_DEPTH, ids.size)
        assertEquals("n9", ids.last())
    }

    @Test
    fun aDenseGraphStaysLinear() {
        // Every layer lists every node of the next: a tree walk would visit 40^9 nodes.
        val layers = (0 until 9).map { layer -> (0 until 8).map { "l${layer}_$it" } }
        val nodes = ArrayList<GenUiNode>()
        nodes += node("root", *layers[0].toTypedArray())
        for ((i, layer) in layers.withIndex()) {
            val next = layers.getOrNull(i + 1).orEmpty()
            for (id in layer) nodes += node(id, *next.toTypedArray())
        }
        assertEquals(1 + 9 * 8, spec(*nodes.toTypedArray()).reachableIds().size)
    }

    @Test
    fun renderableNeedsTheRootAndASupportedVersion() {
        assertFalse(spec(node("a")).isRenderable)
        assertTrue(spec(node("root")).isRenderable)
        assertFalse(spec(node("root")).copy(version = 2).isRenderable)
        assertTrue(GenUiSpec(rootId = "top", nodes = mapOf("top" to node("top"))).isRenderable)
    }

    @Test
    fun snapshotJsonRoundTrips() {
        val original =
            GenUiSpec(
                id = "trip",
                title = "Trip",
                fallback = "A trip",
                rootId = "top",
                initialState =
                    mapOf(
                        "/a" to GenUiValue.Str("x"),
                        "/b" to GenUiValue.Num(1.5),
                        "/c" to GenUiValue.Bool(true),
                        "/d" to GenUiValue.StrList(listOf("p", "q")),
                        "/e" to GenUiValue.Null,
                    ),
                nodes =
                    mapOf(
                        "top" to
                            GenUiNode(
                                "top",
                                "Button",
                                props = JsonValue.Obj(mapOf("label" to JsonValue.Str("Go"))),
                                visible =
                                    GenUiExpr.And(
                                        listOf(
                                            GenUiExpr.Truthy("/c"),
                                            GenUiExpr.Not(GenUiExpr.Eq("/a", GenUiValue.Str("y"))),
                                        )
                                    ),
                                on =
                                    mapOf(
                                        "click" to GenUiAction.OpenUrl("https://example.com/a?b=c")
                                    ),
                            )
                    ),
            )
        assertEquals(original, GenUiSpec.fromSnapshotJson(original.toSnapshotJson()).getOrThrow())
        assertIs<crow.schema.ParseResult.Failure>(GenUiSpec.fromSnapshotJson("[1]"))
        assertIs<crow.schema.ParseResult.Failure>(GenUiSpec.fromSnapshotJson("{"))
    }

    @Test
    fun fallbackTextReplacesEachCardAndKeepsOtherCode() {
        val markdown =
            """
            Here is your plan.

            ```crow-ui
            {"v":1,"op":"meta","fallback":"Sat: temples. Sun: bamboo."}
            {"op":"node","id":"root","type":"Card"}
            ```

            ```kotlin
            val fence = "```crow-ui"
            ```

            ~~~crow-ui
            {"op":"node","id":"root","type":"Card"}
            ~~~
            Enjoy!
            ````crow-ui
            {"v":1,"op":"meta","fallback":"Unclosed card"}
            """
                .trimIndent()
        assertEquals(
            """
            Here is your plan.

            Sat: temples. Sun: bamboo.

            ```kotlin
            val fence = "```crow-ui"
            ```

            Enjoy!
            Unclosed card
            """
                .trimIndent(),
            GenUiSpec.extractFallbackText(markdown),
        )
        assertEquals("No cards here", GenUiSpec.extractFallbackText("No cards here"))
    }

    @Test
    fun valuesReadAndPrintAsExpected() {
        assertEquals(GenUiValue.Num(3.0), GenUiValue.fromJson(JsonValue.Number("3")))
        assertEquals("3", GenUiValue.Num(3.0).displayText())
        assertEquals("0.1", GenUiValue.Num(0.1).displayText())
        assertEquals("1234567.25", GenUiValue.Num(1234567.25).displayText())
        assertEquals("a, b", GenUiValue.StrList(listOf("a", "b")).displayText())
        assertEquals(null, GenUiValue.fromJson(JsonParser.parse("""{"a":1}""").getOrThrow()))
        assertEquals(null, GenUiValue.fromJson(JsonParser.parse("""["a",1]""").getOrThrow()))
        assertEquals(null, GenUiValue.fromJson(JsonValue.Number("1e999")))
        assertFalse(GenUiValue.Str("").isTruthy)
        assertTrue(GenUiValue.Num(-1.0).isTruthy)
    }
}
