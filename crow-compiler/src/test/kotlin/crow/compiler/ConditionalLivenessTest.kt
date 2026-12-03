package crow.compiler

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * An argument whose only dynamic part is reading the caller's props is live only if one of those
 * props is: a static call passes a plain value (no getter, no binding, evaluated once).
 */
class ConditionalLivenessTest {

    private val app =
        """
        import crow.runtime.*
        import crow.signals.*

        class Rec(val log: MutableList<String>) : UiScope

        val Prefixes = arrayOf("a", "b", "c")

        @Ui fun Label(text: String) {
            val log = (currentUiScope() as Rec).log
            val live = liveProp(text)
            if (live == null) log += "static " + untrack { text }
            else renderEffect({ live.get() }) { v, _ -> log += "live " + v }
        }

        @Ui fun Feed(iteration: Int, rows: Int) {
            repeat(rows) { i ->
                Label("Item ${'$'}iteration-${'$'}i " + Prefixes[i % Prefixes.size])
            }
        }

        fun runStatic(): List<String> {
            val log = mutableListOf<String>()
            root { invokeUi({ Feed(7, 2) }, Rec(log)) }
            return log
        }

        fun runLive(): List<String> {
            val log = mutableListOf<String>()
            val n = signal(1)
            root { invokeUi({ Feed(n.value, 2) }, Rec(log)) }
            n.value = 2
            flush()
            return log
        }
        """
            .trimIndent()

    @Test
    fun staticCallsPassPlainValuesAndLiveCallsStayLive() {
        val result = TestCompiler.compile("conditional-liveness", mapOf("App.kt" to app)).assertOk()
        assertEquals(
            listOf("static Item 7-0 a", "static Item 7-1 b"),
            result.call("AppKt", "runStatic"),
        )
        assertEquals(
            listOf("live Item 1-0 a", "live Item 1-1 b", "live Item 2-0 a", "live Item 2-1 b"),
            result.call("AppKt", "runLive"),
        )
    }

    @Test
    fun indexingATopLevelArrayWithALoopVariableIsStatic() {
        val result =
            TestCompiler.compile(
                    "static-array-index",
                    mapOf(
                        "Colors.kt" to "val Colors = intArrayOf(10, 20, 30)",
                        "App.kt" to
                            """
                            import crow.runtime.*
                            import crow.signals.*

                            class Rec(val log: MutableList<String>) : UiScope

                            @Ui fun Dot(color: Int) {
                                val log = (currentUiScope() as Rec).log
                                log += if (liveIntProp(color) == null) "static" else "live"
                            }

                            @Ui fun Dots() {
                                repeat(2) { i -> Dot(Colors[i % Colors.size]) }
                            }

                            fun run(): List<String> {
                                val log = mutableListOf<String>()
                                root { invokeUi({ Dots() }, Rec(log)) }
                                return log
                            }
                            """
                                .trimIndent(),
                    ),
                )
                .assertOk()
        assertEquals(listOf("static", "static"), result.call("AppKt", "run"))
    }

    @Test
    fun theE1CallShapeIsStaticWhenCalledStatically() {
        val result =
            TestCompiler.compile(
                    "static-e1-shape",
                    mapOf(
                        "Colors.kt" to "val Avatars = intArrayOf(10, 20, 30)",
                        "App.kt" to
                            """
                            import crow.runtime.*
                            import crow.signals.*

                            class Rec(val log: MutableList<String>) : UiScope

                            @Ui inline fun Col(content: @Ui () -> Unit) { content() }

                            @Ui fun Row(title: String, @Once initialCount: Int, avatar: Int) {
                                val log = (currentUiScope() as Rec).log
                                log += (if (liveProp(title) == null) "title static" else "title live") + ", " +
                                    (if (liveIntProp(avatar) == null) "avatar static" else "avatar live")
                            }

                            @Ui fun Feed(iteration: Int, rows: Int) {
                                Col {
                                    Col {
                                        repeat(rows) { i ->
                                            Row(title = "Item ${'$'}iteration-${'$'}i", initialCount = untrack { iteration } * 100_000 + i, avatar = Avatars[i % Avatars.size])
                                        }
                                    }
                                }
                            }

                            fun run(): List<String> {
                                val log = mutableListOf<String>()
                                root { invokeUi({ Feed(3, 2) }, Rec(log)) }
                                return log
                            }
                            """
                                .trimIndent(),
                    ),
                )
                .assertOk()
        assertEquals(
            listOf("title static, avatar static", "title static, avatar static"),
            result.call("AppKt", "run"),
        )
    }

    @Test
    fun topLevelValsAreJudgedTheSameAcrossModulesAndCustomGettersStayLive() {
        // A default-getter val is static whether it was compiled now or read from class files
        // (another module; or this module's unchanged files in an incremental build). A val with
        // a custom getter can run code that reads state, so reading it stays live.
        val lib =
            TestCompiler.compile(
                    "static-lib",
                    mapOf(
                        "Lib.kt" to
                            """
                            package lib
                            import crow.signals.*
                            val Colors = intArrayOf(10, 20, 30)
                            val level = signal(1)
                            val CurrentLevel: Int get() = level.value
                            """
                                .trimIndent()
                    ),
                )
                .assertOk()
        val app =
            TestCompiler.compile(
                    "static-app",
                    mapOf(
                        "Local.kt" to
                            """
                            import crow.signals.*
                            val LocalLevel: Int get() = lib.level.value * 10
                            """
                                .trimIndent(),
                        "App.kt" to
                            """
                            import crow.runtime.*
                            import crow.signals.*
                            import lib.*

                            class Rec(val log: MutableList<String>) : UiScope

                            @Ui fun Dot(@Once name: String, color: Int) {
                                val log = (currentUiScope() as Rec).log
                                val live = liveIntProp(color)
                                if (live == null) log += name + " static " + untrack { color }
                                else renderEffect({ live.get() }) { v, _ -> log += name + " live " + v }
                            }

                            @Ui fun Dots() {
                                Dot("array", Colors[1])
                                Dot("custom", CurrentLevel)
                                Dot("local-custom", LocalLevel)
                            }

                            fun run(): List<String> {
                                val log = mutableListOf<String>()
                                root { invokeUi({ Dots() }, Rec(log)) }
                                level.value = 2
                                flush()
                                return log
                            }
                            """
                                .trimIndent(),
                    ),
                    dependencies = listOf(lib),
                )
                .assertOk()
        assertEquals(
            listOf(
                "array static 20",
                "custom live 1",
                "local-custom live 10",
                "custom live 2",
                "local-custom live 20",
            ),
            app.call("AppKt", "run"),
        )
    }

    @Test
    fun largeExpressionsKeepTheirGetter() {
        // Conditional liveness copies the expression (the static path) and tests each prop: past a
        // few props or a small size, that costs more code than the getter it saves. Such an
        // argument keeps its getter even when every prop is static (correct, just not specialized).
        val result =
            TestCompiler.compile(
                    "conditional-limit",
                    mapOf(
                        "App.kt" to
                            """
                            import crow.runtime.*
                            import crow.signals.*

                            class Rec(val log: MutableList<String>) : UiScope

                            @Ui fun Label(text: String) {
                                val log = (currentUiScope() as Rec).log
                                log += (if (liveProp(text) == null) "static " else "getter ") + untrack { text }
                            }

                            @Ui fun Card(a: Int, b: Int, c: Int, d: Int) {
                                Label("${'$'}a-${'$'}b-${'$'}c")
                                Label("${'$'}a-${'$'}b-${'$'}c-${'$'}d")
                            }

                            fun run(): List<String> {
                                val log = mutableListOf<String>()
                                root { invokeUi({ Card(1, 2, 3, 4) }, Rec(log)) }
                                return log
                            }
                            """
                                .trimIndent()
                    ),
                )
                .assertOk()
        assertEquals(listOf("static 1-2-3", "getter 1-2-3-4"), result.call("AppKt", "run"))
    }
}
