package crow.compiler

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A recording scope with regions: each region logs what it shows and when it is cleared. */
private const val REGIONS =
    """
import crow.runtime.*
import crow.signals.*

class Rec(val name: String, val log: MutableList<String>) : UiScope {
    private var regions = 0
    override fun openRegion(): UiRegion {
        val regionName = name + "/" + (regions++)
        return object : UiRegion {
            override val scope: UiScope = Rec(regionName, log)
            override fun clear() { log += "clear " + regionName }
        }
    }
}

@Ui fun Leaf(text: String) {
    val scope = currentUiScope() as Rec
    scope.log += scope.name + ":" + text
}
"""

class ControlFlowLoweringTest {

    private fun run(name: String, app: String): List<String> {
        val result =
            TestCompiler.compile(name, mapOf("Regions.kt" to REGIONS, "App.kt" to app)).assertOk()
        @Suppress("UNCHECKED_CAST")
        return result.call("AppKt", "run") as List<String>
    }

    @Test
    fun ifElseSwitchesBranches() {
        val log =
            run(
                "cf-if-else",
                """
                import crow.runtime.*
                import crow.signals.*

                @Ui fun App(flag: Signal<Boolean>) {
                    Leaf("before")
                    if (flag.value) Leaf("on") else Leaf("off")
                    Leaf("after")
                }

                fun run(): List<String> {
                    val log = mutableListOf<String>()
                    val flag = signal(true)
                    root { invokeUi({ App(flag) }, Rec("root", log)) }
                    log += "--"
                    flag.value = false
                    flush()
                    log += "--"
                    flag.value = false // no change: no re-mount
                    flush()
                    flag.value = true
                    flush()
                    return log
                }
                """
                    .trimIndent(),
            )
        assertEquals(
            listOf(
                "root:before",
                "clear root/0",
                "root/0:on",
                "root:after",
                "--",
                "clear root/0",
                "root/0:off",
                "--",
                "clear root/0",
                "root/0:on",
            ),
            log,
        )
    }

    @Test
    fun ifWithoutElseAndWhenWithoutSubject() {
        val log =
            run(
                "cf-when",
                """
                import crow.runtime.*
                import crow.signals.*

                @Ui fun App(n: Signal<Int>) {
                    if (n.value > 10) Leaf("big")
                    when {
                        n.value < 0 -> Leaf("negative")
                        n.value == 0 -> Leaf("zero")
                        else -> Leaf("positive " + n.value)
                    }
                }

                fun run(): List<String> {
                    val log = mutableListOf<String>()
                    val n = signal(0)
                    root { invokeUi({ App(n) }, Rec("root", log)) }
                    log += "--"
                    n.value = 20
                    flush()
                    log += "--"
                    n.value = -1
                    flush()
                    return log
                }
                """
                    .trimIndent(),
            )
        assertEquals(
            listOf(
                "clear root/0",
                "clear root/1",
                "root/1:zero",
                "--",
                "clear root/0",
                "root/0:big",
                "clear root/1",
                "root/1:positive 20",
                "--",
                "clear root/0",
                "clear root/1",
                "root/1:negative",
            ),
            log,
        )
    }

    @Test
    fun nestedBranchesAndBranchesInsideContentLambdas() {
        val log =
            run(
                "cf-nested",
                """
                import crow.runtime.*
                import crow.signals.*

                @Ui fun Group(content: @Ui () -> Unit) {
                    Leaf("group")
                    content()
                }

                @Ui fun App(a: Signal<Boolean>, b: Signal<Boolean>) {
                    Group {
                        if (a.value) {
                            Leaf("a")
                            if (b.value) Leaf("a+b")
                        }
                    }
                }

                fun run(): List<String> {
                    val log = mutableListOf<String>()
                    val a = signal(true)
                    val b = signal(false)
                    root { invokeUi({ App(a, b) }, Rec("root", log)) }
                    log += "--"
                    b.value = true
                    flush()
                    log += "--"
                    a.value = false
                    flush()
                    return log
                }
                """
                    .trimIndent(),
            )
        assertEquals(
            listOf(
                "root:group",
                "clear root/0",
                "root/0:a",
                "clear root/0/0",
                "--",
                "clear root/0/0",
                "root/0/0:a+b",
                "--",
                "clear root/0",
            ),
            log,
        )
    }

    @Test
    fun leavingABranchDisposesWhatItCreated() {
        val log =
            run(
                "cf-dispose",
                """
                import crow.runtime.*
                import crow.signals.*

                @Ui fun Ticker(source: Signal<Int>) {
                    val log = (currentUiScope() as Rec).log
                    renderEffect({ source.value }) { v, _ -> log += "tick " + v }
                    onCleanup { log += "ticker disposed" }
                }

                @Ui fun App(show: Signal<Boolean>, source: Signal<Int>) {
                    if (show.value) Ticker(source)
                }

                fun run(): List<String> {
                    val log = mutableListOf<String>()
                    val show = signal(true)
                    val source = signal(1)
                    root { invokeUi({ App(show, source) }, Rec("root", log)) }
                    source.value = 2
                    flush()
                    show.value = false
                    flush()
                    source.value = 3 // the ticker is gone: no more ticks
                    flush()
                    return log
                }
                """
                    .trimIndent(),
            )
        assertEquals(
            listOf("clear root/0", "tick 1", "tick 2", "ticker disposed", "clear root/0"),
            log,
        )
    }

    @Test
    fun whenWithSubjectIsRejectedForNow() {
        val result =
            TestCompiler.compile(
                "cf-when-subject",
                mapOf(
                    "Regions.kt" to REGIONS,
                    "App.kt" to
                        """
                        import crow.runtime.*
                        import crow.signals.*

                        @Ui fun App(n: Signal<Int>) {
                            when (n.value) {
                                0 -> Leaf("zero")
                                else -> Leaf("other")
                            }
                        }
                        """
                            .trimIndent(),
                ),
            )
        assertFalse(result.ok)
        assertTrue("when (subject)" in result.messages, result.messages)
    }

    // A loop in a class's init block or a property initializer is outside any function: the
    // lowering's loop bookkeeping crashed on it (seen compiling crow-router's RouteTable).
    @Test
    fun loopsInInitBlocksAndPropertyInitializersCompile() {
        val result =
            TestCompiler.compile(
                    "cf-init-loops",
                    mapOf(
                        "Table.kt" to
                            """
                            class Table(items: List<Int>) {
                                val doubled = ArrayList<Int>().also { out -> for (i in items) out += i * 2 }
                                var count = 0

                                init {
                                    var i = 0
                                    while (i < items.size) { count += items[i]; i++ }
                                    do { count++ } while (count < 0)
                                }
                            }

                            fun run(): Any = Table(listOf(1, 2, 3)).let { listOf(it.doubled, it.count) }
                            """
                                .trimIndent()
                    ),
                )
                .assertOk()
        assertEquals(listOf(listOf(2, 4, 6), 7), result.call("TableKt", "run"))
    }
}
