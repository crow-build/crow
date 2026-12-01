package crow.compiler

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ThunkTableTest {

    private val prelude =
        """
        import crow.runtime.*
        import crow.signals.*

        class Rec(val log: MutableList<String> = mutableListOf()) : UiScope {
            override fun openRegion(): UiRegion = object : UiRegion {
                override val scope: UiScope = this@Rec
                override fun clear() {}
            }
        }

        @Ui fun Show(label: String, value: Int, on: Boolean) {
            val log = (currentUiScope() as Rec).log
            renderEffect({ label + "=" + value + (if (on) "!" else "") }) { v, _ -> log += v }
        }
        """
            .trimIndent()

    @Test
    fun dynamicArgumentsStayLiveThroughATable() {
        val result =
            TestCompiler.compile(
                    "tables-live",
                    mapOf(
                        "Prelude.kt" to prelude,
                        "App.kt" to
                            """
                            import crow.runtime.*
                            import crow.signals.*

                            @Ui fun Screen(n: Signal<Int>, items: List<String>) {
                                Show("a" + n.value, n.value * 2, n.value > 1)      // three table entries (Ref, Int, Boolean)
                                Show("b", n.value + 100, false)                    // one more Int entry
                                repeat(2) { i -> Show("r" + i, n.value + i, true) } // uses the loop variable: own getters
                                val late = "late"
                                Show(late + n.value, 0, true)                       // declared after the table: own getter
                                for (item in items) Show(item, n.value, false)      // loop variable: own getters
                            }

                            fun run(): List<String> {
                                val rec = Rec()
                                val n = signal(1)
                                root { invokeUi({ Screen(n, listOf("x")) }, rec) }
                                rec.log += "--"
                                n.value = 2
                                flush()
                                return rec.log
                            }
                            """
                                .trimIndent(),
                    ),
                )
                .assertOk()
        assertEquals(
            listOf(
                "a1=2",
                "b=101",
                "r0=1!",
                "r1=2!",
                "late1=0!",
                "x=1",
                "--",
                "a2=4!",
                "b=102",
                "r0=2!",
                "r1=3!",
                "late2=0!",
                "x=2",
            ),
            result.call("AppKt", "run"),
        )
    }

    @Test
    fun aTableReplacesPerArgumentClosures() {
        val result =
            TestCompiler.compile(
                    "tables-bytecode",
                    mapOf(
                        "Prelude.kt" to prelude,
                        "App.kt" to
                            """
                            import crow.runtime.*
                            import crow.signals.*

                            @Ui fun Screen(n: Signal<Int>) {
                                Show("a" + n.value, n.value * 2, n.value > 1)
                                Show("b" + n.value, n.value + 1, n.value > 5)
                            }
                            """
                                .trimIndent(),
                    ),
                )
                .assertOk()
        val process =
            ProcessBuilder("javap", "-c", "-p", "-cp", result.outDir.absolutePath, "AppKt")
                .redirectErrorStream(true)
                .start()
        val code = process.inputStream.bufferedReader().readText()
        val screen = code.substringAfter("void Screen(").substringBefore("return")
        // One table closure per kind used (Ref, Int, Boolean); six slots instead of six closures.
        assertEquals(3, Regex("invokedynamic").findAll(screen).count(), screen)
        assertEquals(
            6,
            Regex("crow/signals/(Ref|Int|Boolean)Slot.\"<init>\"").findAll(screen).count(),
            screen,
        )
        assertTrue("RefTable" in screen && "IntTable" in screen && "BooleanTable" in screen, screen)
    }
}
