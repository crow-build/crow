package crow.genui

import crow.schema.JsonParser
import crow.schema.ParseResult
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class GenUiExprAndActionTest {
    private fun expr(json: String) = GenUiExpr.fromJson(JsonParser.parse(json).getOrThrow())

    private fun action(json: String) = GenUiAction.fromJson(JsonParser.parse(json).getOrThrow())

    @Test
    fun expressionsEvaluateAgainstState() {
        val state = mapOf("/day" to GenUiValue.Str("sun"), "/n" to GenUiValue.Num(0.0))
        val read = { path: String -> state[path] ?: GenUiValue.Null }
        fun eval(json: String) = expr(json).getOrThrow().evaluate(read)
        assertTrue(eval("""{"${'$'}eq":["/day","sun"]}"""))
        assertFalse(eval("""{"${'$'}eq":["/n","0"]}"""))
        assertTrue(eval("""{"${'$'}eq":["/n",0]}"""))
        assertTrue(eval("""{"${'$'}neq":["/day","sat"]}"""))
        assertFalse(eval("""{"${'$'}truthy":"/n"}"""))
        assertFalse(eval("""{"${'$'}truthy":"/missing"}"""))
        assertTrue(eval("""{"${'$'}or":[false,{"${'$'}not":{"${'$'}truthy":"/n"}}]}"""))
        assertFalse(eval("""{"${'$'}and":[true,{"${'$'}eq":["/day","sat"]}]}"""))
        assertTrue(eval("true"))
    }

    @Test
    fun expressionsRejectAnythingOutsideTheClosedSet() {
        val rejected =
            listOf(
                """{"${'$'}not":{"${'$'}not":{"${'$'}not":{"${'$'}truthy":"/a"}}}}""",
                """{"${'$'}or":[${(1..9).joinToString(",") { """{"${'$'}truthy":"/a"}""" }}]}""",
                """{"${'$'}eq":["/a",{"x":1}]}""",
                """{"${'$'}eq":["a",1]}""",
                """{"${'$'}eq":["/a"]}""",
                """{"${'$'}truthy":"/a","${'$'}not":true}""",
                """{"${'$'}and":[]}""",
                """{"${'$'}eval":"1"}""",
                """"/a"""",
                "1",
            )
        for (json in rejected) assertIs<ParseResult.Failure>(expr(json), json)
        assertIs<ParseResult.Success<GenUiExpr>>(
            expr("""{"${'$'}not":{"${'$'}not":{"${'$'}truthy":"/a"}}}""")
        )
        assertIs<ParseResult.Success<GenUiExpr>>(
            expr("""{"${'$'}or":[${(1..8).joinToString(",") { """{"${'$'}truthy":"/a"}""" }}]}""")
        )
    }

    @Test
    fun expressionsRoundTripThroughJson() {
        val original =
            GenUiExpr.Or(
                listOf(GenUiExpr.Neq("/a", GenUiValue.StrList(listOf("x"))), GenUiExpr.Const(false))
            )
        assertEquals(original, GenUiExpr.fromJson(original.toJson()).getOrThrow())
    }

    @Test
    fun actionsParseFromTheClosedSet() {
        assertEquals(
            GenUiAction.SetState("/day", GenUiValue.Str("sun")),
            action("""{"action":"set_state","path":"/day","value":"sun"}""").getOrThrow(),
        )
        assertEquals(
            GenUiAction.SendMessage("Hi", listOf("/a")),
            action("""{"action":"send_message","text":"  Hi ","includeState":["/a","/a"]}""")
                .getOrThrow(),
        )
        assertEquals(
            "set_alarm",
            (action("""{"action":"call_tool","tool":"set_alarm"}""").getOrThrow()
                    as GenUiAction.CallTool)
                .tool,
        )
        assertEquals(
            GenUiAction.OpenUrl("https://example.com/x?y=1"),
            action("""{"action":"open_url","url":"https://example.com/x?y=1"}""").getOrThrow(),
        )
        for (json in
            listOf(
                """{"action":"run_js","code":"x"}""",
                """{"action":"send_message","text":"   "}""",
                """{"action":"send_message","text":"${"x".repeat(2001)}"}""",
                """{"action":"set_state","path":"day","value":1}""",
                """{"action":"set_state","path":"/day","value":{"a":1}}""",
                """{"action":"call_tool","tool":"rm -rf"}""",
                """{"action":"call_tool","tool":"x","args":[1]}""",
                """{"text":"x"}""",
            )) {
            assertIs<ParseResult.Failure>(action(json), json)
        }
    }

    @Test
    fun onlyPlainHttpsLinksOpen() {
        val safe =
            listOf(
                "https://example.com",
                "https://example.com/a/b?c=d#e",
                "https://xn--r8jz45g.jp/",
            )
        val unsafe =
            listOf(
                "http://example.com",
                "javascript:alert(1)",
                "intent://scan#Intent;end",
                "file:///sdcard/x",
                "content://contacts",
                "tel:123",
                "raven://settings",
                "HTTPS://example.com",
                "https://user:pass@example.com",
                "https:///path",
                "https://exa mple.com",
                "https://example.com/\u0000",
                "https://example.com\\@evil.test",
                "https://" + "a".repeat(2100) + ".com",
                // A Unicode host can pass for another site; only its punycode form opens.
                "https://例え.jp/",
                "https://аpple.com/",
            )
        for (url in safe) assertTrue(GenUiAction.isSafeHttpsUrl(url), url)
        for (url in unsafe) assertFalse(GenUiAction.isSafeHttpsUrl(url), url)
    }
}
