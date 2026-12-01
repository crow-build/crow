package crow.compiler

import kotlin.test.Test
import kotlin.test.assertEquals

/** `@Props` factories (RFC §6.2): reactive arguments for modifier-like builders. */
class PropsFactoryTest {

    private val lib =
        """
        package lib
        import crow.runtime.*
        import crow.signals.*

        class Rec(val log: MutableList<String> = mutableListOf()) : UiScope

        /** A modifier-like value: carries its own getters, so it is never wrapped in one. */
        @Props
        open class Mod internal constructor(val tint: Int, val tintProp: IntProp?, val next: Mod?) {
            companion object : Mod(0, null, null)
        }

        @Props
        fun Mod.tint(color: Int): Mod = Mod(color, liveIntProp(color), this)

        class Node(val log: MutableList<String>) : IntBindable {
            override fun applyInt(slot: Int, value: Int) { log += "tint=" + value }
        }

        @Ui fun Box(mod: Mod = Mod) {
            val log = (currentUiScope() as Rec).log
            var m: Mod? = mod
            while (m != null && m.next != null) {
                val prop = m.tintProp
                if (prop != null) bindInt(prop, Node(log)) else log += "static tint=" + m.tint
                m = m.next
            }
        }
        """
            .trimIndent()

    @Test
    fun dynamicArgumentsOfPropsFactoriesStayLive() {
        val libResult = TestCompiler.compile("props-factory-lib", mapOf("Lib.kt" to lib)).assertOk()
        val app =
            TestCompiler.compile(
                    "props-factory-app",
                    mapOf(
                        "App.kt" to
                            """
                            import crow.runtime.*
                            import crow.signals.*
                            import lib.*

                            @Ui fun Screen(liked: Signal<Boolean>) {
                                Box(Mod.tint(7))                                      // static: no getter
                                Box(Mod.tint(if (liked.value) 1 else 2))              // live in the argument
                                val m = Mod.tint(if (liked.value) 10 else 20)         // live through a val (no CR1001)
                                Box(m)
                            }

                            fun run(): List<String> {
                                val rec = Rec()
                                val liked = signal(false)
                                root { invokeUi({ Screen(liked) }, rec) }
                                rec.log += "--"
                                liked.value = true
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
            listOf("static tint=7", "tint=2", "tint=20", "--", "tint=1", "tint=10"),
            app.call("AppKt", "run"),
        )
    }
}
