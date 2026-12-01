package crow.compiler

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A `@Ui` lambda's parameters are props, like a component's: a dynamic argument reaches the lambda
 * as a getter, so what the lambda built updates in place instead of being rebuilt.
 */
class LambdaPropsTest {

    private val app =
        """
        import crow.runtime.*
        import crow.signals.*

        class Rec(val log: MutableList<String>) : UiScope

        @Ui fun Label(text: String) {
            val log = (currentUiScope() as Rec).log
            val live = liveProp(text)
            if (live == null) log += "static " + untrack { text }
            else renderEffect({ live.get() }) { v, _ -> log += "live " + v }
        }

        @Ui fun Count(n: Int) {
            val log = (currentUiScope() as Rec).log
            val live = liveIntProp(n)
            if (live == null) log += "static " + n
            else renderEffect({ live.get() }) { v, _ -> log += "live " + v }
        }

        // Forwards its own prop to the lambda.
        @Ui fun Each(item: String, content: @Ui (String) -> Unit) { content(item) }

        // Passes a dynamic expression (a getter is made at the call).
        @Ui fun Doubled(n: Signal<Int>, content: @Ui (Int) -> Unit) { content(n.value * 2) }

        // The lambda's parameter is read once.
        @Ui fun Once(item: String, content: @Ui (@Once String) -> Unit) { content(item) }

        fun run(): List<String> {
            val log = mutableListOf<String>()
            val n = signal(1)
            root {
                invokeUi({
                    Each("x") { v -> Label(v) }
                    Each("n" + n.value) { v -> Label(v) }
                    Doubled(n) { v -> Count(v) }
                    Once("n" + n.value) { v -> Label(v) }
                }, Rec(log))
            }
            log += "--"
            n.value = 2
            flush()
            return log
        }
        """
            .trimIndent()

    @Test
    fun lambdaParametersUpdateInPlace() {
        val result = TestCompiler.compile("lambda-props", mapOf("App.kt" to app)).assertOk()
        assertEquals(
            listOf("static x", "live n1", "live 2", "static n1", "--", "live n2", "live 4"),
            result.call("AppKt", "run"),
        )
    }
}

/** Contexts (the Crow CompositionLocal) provided and read from UI code. */
class ContextTest {
    @Test
    fun aContextProvidedInUiCodeReachesTheComponentsInside() {
        val result =
            TestCompiler.compile(
                    "context-ui",
                    mapOf(
                        "App.kt" to
                            """
                            import crow.runtime.*
                            import crow.signals.*

                            class Rec(val log: MutableList<String>) : UiScope

                            val LocalTheme = contextOf("light")

                            @Ui fun Leaf(@Once name: String) {
                                (currentUiScope() as Rec).log += name + ":" + LocalTheme.current
                            }

                            @Ui fun App() {
                                Leaf("outside")
                                LocalTheme("dark") {
                                    Leaf("inside")
                                    LocalTheme("contrast") { Leaf("nested") }
                                }
                                Leaf("after")
                            }

                            fun run(): List<String> {
                                val log = mutableListOf<String>()
                                root { invokeUi({ App() }, Rec(log)) }
                                return log
                            }
                            """
                                .trimIndent()
                    ),
                )
                .assertOk()
        assertEquals(
            listOf("outside:light", "inside:dark", "nested:contrast", "after:light"),
            result.call("AppKt", "run"),
        )
    }
}
