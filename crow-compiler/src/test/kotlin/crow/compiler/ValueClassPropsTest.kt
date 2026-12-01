package crow.compiler

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Value-class parameters (`Dp`, `Duration`) on `@Ui` functions, including generic ones with
 * defaults called from another module: what `NavHost(hold: Duration)` and
 * `LazyVerticalGrid(spacing: Dp)` need.
 */
class ValueClassPropsTest {

    private val lib =
        """
        package lib
        import crow.runtime.*
        import crow.signals.*

        @JvmInline value class Dp(val value: Float)
        val Int.dp: Dp get() = Dp(toFloat())

        class Rec(val log: MutableList<String> = mutableListOf()) : UiScope

        @Ui
        fun <T> Items(@Once items: List<T>, spacing: Dp = 4.dp, @Once label: String = "items") {
            val log = (currentUiScope() as Rec).log
            log += label + ":" + items.size + " spacing=" + untrack { spacing }.value
            renderEffect({ spacing }) { s, prev -> if (prev != null) log += label + ":spacing=" + s.value }
        }

        @Ui
        fun Wait(@Once hold: kotlin.time.Duration = kotlin.time.Duration.parse("150ms")) {
            (currentUiScope() as Rec).log += "hold=" + hold.inWholeMilliseconds
        }
        """
            .trimIndent()

    @Test
    fun genericUiFunctionsTakeValueClassParametersWithDefaultsAcrossModules() {
        val libResult = TestCompiler.compile("value-class-lib", mapOf("Lib.kt" to lib)).assertOk()
        val app =
            TestCompiler.compile(
                    "value-class-app",
                    mapOf(
                        "App.kt" to
                            """
                            import crow.runtime.*
                            import crow.signals.*
                            import lib.*

                            @Ui fun Screen(gap: Signal<Int>) {
                                Items(listOf(1, 2, 3))                                   // default
                                Items(listOf("a"), spacing = 8.dp, label = "fixed")      // static
                                Items(listOf('x', 'y'), spacing = gap.value.dp, label = "live")
                                Wait()
                                Wait(kotlin.time.Duration.parse("300ms"))
                            }

                            fun run(): List<String> {
                                val rec = Rec()
                                val gap = signal(2)
                                root { invokeUi({ Screen(gap) }, rec) }
                                flush()
                                gap.value = 6
                                flush()
                                return rec.log
                            }
                            """
                                .trimIndent()
                    ),
                    dependencies = listOf(libResult),
                )
                .assertOk()
        assertEquals(
            listOf(
                "items:3 spacing=4.0",
                "fixed:1 spacing=8.0",
                "live:2 spacing=2.0",
                "hold=150",
                "hold=300",
                "live:spacing=6.0",
            ),
            app.call("AppKt", "run"),
        )
    }
}
