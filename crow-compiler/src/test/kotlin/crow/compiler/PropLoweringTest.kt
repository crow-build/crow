package crow.compiler

import kotlin.test.Test
import kotlin.test.assertEquals

private const val PRELUDE =
    """
import crow.runtime.*
import crow.signals.*

class Rec(val log: MutableList<String> = mutableListOf()) : UiScope

fun log(): MutableList<String> = (currentUiScopeOrNull ?: error("no scope")).log
var currentUiScopeOrNull: Rec? = null
"""

class PropLoweringTest {

    @Test
    fun dynamicArgumentsStayLive() {
        val result =
            TestCompiler.compile(
                    "props-dynamic",
                    mapOf(
                        "Prelude.kt" to PRELUDE,
                        "App.kt" to
                            """
                            import crow.runtime.*
                            import crow.signals.*

                            @Ui fun Label(text: String) {
                                val log = (currentUiScope() as Rec).log
                                renderEffect({ text }) { v, _ -> log += v }
                            }

                            @Ui fun App(n: Signal<Int>) {
                                Label("n=" + n.value)
                                Label("static")
                            }

                            fun run(): List<String> {
                                val rec = Rec()
                                val n = signal(1)
                                root { invokeUi({ App(n) }, rec) }
                                n.value = 2
                                flush()
                                n.value = 3
                                flush()
                                return rec.log
                            }
                            """
                                .trimIndent(),
                    ),
                )
                .assertOk()
        assertEquals(listOf("n=1", "static", "n=2", "n=3"), result.call("AppKt", "run"))
    }

    @Test
    fun forwardingPrimitivesDefaultsAndNullables() {
        val result =
            TestCompiler.compile(
                    "props-kinds",
                    mapOf(
                        "Prelude.kt" to PRELUDE,
                        "App.kt" to
                            """
                            import crow.runtime.*
                            import crow.signals.*

                            @Ui fun Count(value: Int, unit: String = "items") {
                                val log = (currentUiScope() as Rec).log
                                renderEffect({ "${'$'}value ${'$'}unit" }) { v, _ -> log += v }
                            }

                            // Forwards its prop: the child gets the parent's getter.
                            @Ui fun Wrapper(value: Int) { Count(value) }

                            @Ui fun Maybe(text: String?) {
                                val log = (currentUiScope() as Rec).log
                                renderEffect({ text ?: "none" }) { v, _ -> log += v }
                            }

                            @Ui fun App(n: Signal<Int>, t: Signal<String?>) {
                                Wrapper(n.value * 10)
                                Count(5, unit = "apples")
                                Maybe(t.value)
                                Maybe(null)
                            }

                            fun run(): List<String> {
                                val rec = Rec()
                                val n = signal(1)
                                val t = signal<String?>(null)
                                root { invokeUi({ App(n, t) }, rec) }
                                n.value = 2
                                t.value = "hi"
                                flush()
                                return rec.log
                            }
                            """
                                .trimIndent(),
                    ),
                )
                .assertOk()
        assertEquals(
            listOf("10 items", "5 apples", "none", "none", "20 items", "hi"),
            result.call("AppKt", "run"),
        )
    }

    @Test
    fun handlersNeverSeeStaleProps() {
        val result =
            TestCompiler.compile(
                    "props-closures",
                    mapOf(
                        "Prelude.kt" to PRELUDE,
                        "App.kt" to
                            """
                            import crow.runtime.*
                            import crow.signals.*

                            val handlers = mutableListOf<() -> String>()

                            // The handler is created once, at mount, and reads the prop later.
                            @Ui fun Holder(value: Int) { handlers += { "clicked ${'$'}value" } }

                            @Ui fun App(n: Signal<Int>) { Holder(n.value) }

                            fun run(): String {
                                val n = signal(1)
                                root { invokeUi({ App(n) }, Rec()) }
                                n.value = 7 // no flush needed: the handler reads the current value
                                return handlers.single()()
                            }
                            """
                                .trimIndent(),
                    ),
                )
                .assertOk()
        assertEquals("clicked 7", result.call("AppKt", "run"))
    }

    @Test
    fun propsAcrossModules() {
        val lib =
            TestCompiler.compile(
                    "props-lib",
                    mapOf(
                        "Prelude.kt" to PRELUDE,
                        "Lib.kt" to
                            """
                            package lib
                            import crow.runtime.*
                            import crow.signals.*
                            import Rec

                            @Ui fun Label(text: String, size: Float = 14f) {
                                val log = (currentUiScope() as Rec).log
                                renderEffect({ text + "@" + size }) { v, _ -> log += v }
                            }
                            """
                                .trimIndent(),
                    ),
                )
                .assertOk()
        val app =
            TestCompiler.compile(
                    "props-app",
                    mapOf(
                        "App.kt" to
                            """
                            import crow.runtime.*
                            import crow.signals.*
                            import lib.Label

                            @Ui fun Screen(name: Signal<String>, big: Signal<Boolean>) {
                                Label("hello " + name.value, size = if (big.value) 24f else 14f)
                                Label("fixed")
                            }

                            fun run(): List<String> {
                                val rec = Rec()
                                val name = signal("ada")
                                val big = signal(false)
                                root { invokeUi({ Screen(name, big) }, rec) }
                                name.value = "grace"
                                flush()
                                big.value = true
                                flush()
                                return rec.log
                            }
                            """
                                .trimIndent()
                    ),
                    dependencies = listOf(lib),
                )
                .assertOk()
        assertEquals(
            listOf("hello ada@14.0", "fixed@14.0", "hello grace@14.0", "hello grace@24.0"),
            app.call("AppKt", "run"),
        )
    }
}

class PropBytecodeTest {

    private fun javap(result: TestCompiler.Result, className: String): String {
        val process =
            ProcessBuilder("javap", "-c", "-p", "-cp", result.outDir.absolutePath, className)
                .redirectErrorStream(true)
                .start()
        return process.inputStream.bufferedReader().readText().also { process.waitFor() }
    }

    @Test
    fun staticArgumentsPassANullGetterAndAllocateNothing() {
        val result =
            TestCompiler.compile(
                    "props-bytecode",
                    mapOf(
                        "App.kt" to
                            """
                            import crow.runtime.*

                            @Ui fun Leaf(text: String, size: Int) {}

                            @Ui fun Static() { Leaf("a", 3) }

                            @Ui fun Dynamic(items: List<String>) { Leaf(items.first(), items.size) }
                            """
                                .trimIndent()
                    ),
                )
                .assertOk()
        val code = javap(result, "AppKt")
        val leafSignature =
            "Method Leaf:(Ljava/lang/String;ILcrow/signals/Prop;Lcrow/signals/IntProp;Lcrow/runtime/UiScope;)V"
        kotlin.test.assertTrue(
            leafSignature in code,
            "dual-slot ABI: (raw, raw, getters..., scope)\n$code",
        )

        val static = code.substringAfter("Static(").substringBefore("return")
        kotlin.test.assertFalse(
            "invokedynamic" in static,
            "static call must not create getters\n$static",
        )
        kotlin.test.assertTrue(
            static.contains("aconst_null"),
            "static call passes null getters\n$static",
        )

        val dynamic = code.substringAfter("Dynamic(").substringBefore("return")
        kotlin.test.assertEquals(
            2,
            Regex("invokedynamic").findAll(dynamic).count(),
            "one getter per dynamic argument\n$dynamic",
        )
    }
}

class LivePropTest {

    @Test
    fun livePropIsTheGetterOnlyForDynamicArguments() {
        val result =
            TestCompiler.compile(
                    "live-prop",
                    mapOf(
                        "App.kt" to
                            """
                            import crow.runtime.*
                            import crow.signals.*

                            class Rec(val log: MutableList<String> = mutableListOf()) : UiScope

                            class Sink(val log: MutableList<String>) : Bindable<String> {
                                override fun apply(slot: Int, value: String) { log += value }
                            }

                            @Ui fun Label(text: String) {
                                val log = (currentUiScope() as Rec).log
                                log += "mount " + untrack { text }
                                liveProp(text)?.let { bind(it, Sink(log)) }
                            }

                            @Ui fun App(n: Signal<Int>) {
                                Label("static")
                                Label("n=" + n.value)
                            }

                            fun run(): List<String> {
                                val rec = Rec()
                                val n = signal(1)
                                root { invokeUi({ App(n) }, rec) }
                                n.value = 2
                                flush()
                                return rec.log
                            }
                            """
                                .trimIndent()
                    ),
                )
                .assertOk()
        // The static label mounts and never binds; the dynamic one binds and updates.
        assertEquals(listOf("mount static", "mount n=1", "n=1", "n=2"), result.call("AppKt", "run"))
    }
}
