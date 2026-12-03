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

    // An early `return` in a reactive branch (a guard clause) means "the rest of the body is the
    // other branch": it failed ART/JVM verification at mount once the branch moved into a lambda.
    @Test
    fun earlyReturnInAReactiveBranchGuardsTheRestOfTheBody() {
        val app =
            """
            import crow.runtime.*
            import crow.signals.*

            @Ui fun App(signedIn: Signal<Boolean>) {
                Leaf("top")
                if (!signedIn.value) {
                    Leaf("sign in")
                    return
                }
                Leaf("content")
            }

            fun run(): List<String> {
                val log = mutableListOf<String>()
                val signedIn = signal(false)
                root { invokeUi({ App(signedIn) }, Rec("root", log)) }
                log += "--"
                signedIn.value = true
                flush()
                log += "--"
                signedIn.value = false
                flush()
                return log
            }
            """
                .trimIndent()
        for (hot in listOf(false, true)) {
            val result =
                TestCompiler.compile(
                        "cf-guard-$hot",
                        mapOf("Regions.kt" to REGIONS, "App.kt" to app),
                        hotReload = hot,
                    )
                    .assertOk()
            @Suppress("UNCHECKED_CAST") val log = result.call("AppKt", "run") as List<String>
            // Hot reload wraps the body in regions of its own: compare what is shown.
            val shown = log.filter { "clear " !in it }.map { it.substringAfter(':') }
            assertEquals(
                listOf("top", "sign in", "--", "content", "--", "sign in"),
                shown,
                "hotReload=$hot",
            )
            if (!hot)
                assertEquals(
                    listOf(
                        "root:top",
                        "clear root/0",
                        "root/0:sign in",
                        "--",
                        "clear root/0",
                        "root/0:content",
                        "--",
                        "clear root/0",
                        "root/0:sign in",
                    ),
                    log,
                )
        }
    }

    /** Runs [app] with and without hot reload; returns what was shown (no region names). */
    private fun shownBothWays(name: String, app: String): List<String> {
        val runs =
            listOf(false, true).map { hot ->
                val result =
                    TestCompiler.compile(
                            "$name-$hot",
                            mapOf("Regions.kt" to REGIONS, "App.kt" to app.trimIndent()),
                            hotReload = hot,
                        )
                        .assertOk()
                @Suppress("UNCHECKED_CAST") val log = result.call("AppKt", "run") as List<String>
                log.filter { "clear " !in it }.map { it.substringAfter(':') }
            }
        assertEquals(runs[0], runs[1], "hot reload shows something else")
        return runs[0]
    }

    @Test
    fun guardsWithoutUiNestedGuardsAndGuardsInUiLambdas() {
        val shown =
            shownBothWays(
                "cf-guards",
                """
                import crow.runtime.*
                import crow.signals.*

                @Ui fun Group(content: @Ui () -> Unit) {
                    Leaf("group")
                    content()
                }

                @Ui fun App(a: Signal<Boolean>, b: Signal<Boolean>) {
                    if (!a.value) return
                    if (b.value) {
                        Leaf("a+b")
                        return
                    } else if (a.value && !b.value) {
                        Leaf("a only")
                    } else {
                        return
                    }
                    Group {
                        if (b.value) return@Group
                        Leaf("inside")
                    }
                    Leaf("tail")
                }

                fun run(): List<String> {
                    val log = mutableListOf<String>()
                    val a = signal(false)
                    val b = signal(false)
                    root { invokeUi({ App(a, b) }, Rec("root", log)) }
                    log += "--"
                    a.value = true
                    flush()
                    log += "--"
                    b.value = true
                    flush()
                    log += "--"
                    b.value = false
                    flush()
                    return log
                }
                """,
            )
        assertEquals(
            listOf(
                "--",
                "a only",
                "group",
                "inside",
                "tail",
                "--",
                "a+b",
                "--",
                "a only",
                "group",
                "inside",
                "tail",
            ),
            shown,
        )
    }

    // A component that returns early with no branch at all still compiles under hot reload, whose
    // body moves into a function of its own.
    @Test
    fun plainEarlyReturnCompilesUnderHotReload() {
        val shown =
            shownBothWays(
                "cf-plain-return",
                """
                import crow.runtime.*
                import crow.signals.*

                @Ui fun App(items: List<String>) {
                    Leaf("first")
                    if (items.isEmpty()) return
                    Leaf(items[0])
                }

                fun run(): List<String> {
                    val log = mutableListOf<String>()
                    root { invokeUi({ App(emptyList()) }, Rec("root", log)) }
                    root { invokeUi({ App(listOf("x")) }, Rec("root", log)) }
                    return log
                }
                """,
            )
        assertEquals(listOf("first", "first", "x"), shown)
    }

    // A branch's props can be read outside effects (layout, draw, a stored lambda) after the
    // subject moved on but before the flush leaves the branch: they still see the branch's own
    // value, so the smart cast holds.
    @Test
    fun aBranchBeingLeftNeverSeesAnotherBranchsSubject() {
        val result =
            TestCompiler.compile(
                    "cf-when-leaving",
                    mapOf(
                        "Regions.kt" to REGIONS,
                        "App.kt" to
                            """
                            import crow.runtime.*
                            import crow.signals.*

                            sealed interface Step
                            data class Phone(val number: String) : Step
                            data class Code(val digits: Int) : Step

                            var peek: (() -> String)? = null

                            @Ui fun Peek(text: String) {
                                peek = { text }
                                Leaf("peek")
                            }

                            @Ui fun App(step: Signal<Step>) {
                                when (val s = step.value) {
                                    is Phone -> Peek(s.number)
                                    is Code -> Leaf("code " + s.digits)
                                }
                            }

                            fun run(): List<String> {
                                val log = mutableListOf<String>()
                                val step = signal<Step>(Phone("1"))
                                root { invokeUi({ App(step) }, Rec("root", log)) }
                                step.value = Phone("2")
                                flush()
                                step.value = Code(4)
                                log += "before flush: " + peek!!()
                                flush()
                                return log
                            }
                            """
                                .trimIndent(),
                    ),
                )
                .assertOk()
        @Suppress("UNCHECKED_CAST") val log = result.call("AppKt", "run") as List<String>
        assertEquals(
            listOf(
                "clear root/0",
                "root/0:peek",
                "before flush: 2",
                "clear root/0",
                "root/0:code 4",
            ),
            log,
        )
    }

    // A return the guard rewrite can't place (inside a loop in a reactive branch) is a located
    // compile error, not bytecode that fails verification at mount.
    @Test
    fun returnInTheMiddleOfAReactiveBranchIsCR1004() {
        for (hot in listOf(false, true)) {
            val result =
                TestCompiler.compile(
                    "cf-cr1004-$hot",
                    mapOf(
                        "Regions.kt" to REGIONS,
                        "App.kt" to
                            """
                            import crow.runtime.*
                            import crow.signals.*

                            @Ui fun App(show: Signal<Boolean>, items: List<String>) {
                                if (show.value) {
                                    for (item in items) {
                                        if (item == "stop") return
                                        Leaf(item)
                                    }
                                }
                            }
                            """
                                .trimIndent(),
                    ),
                    hotReload = hot,
                )
            assertFalse(result.ok, "hotReload=$hot")
            assertTrue("App.kt:7:33: error: [CR1004]" in result.messages, result.messages)
            assertTrue("leaves 'App'" in result.messages, result.messages)
        }
    }

    @Test
    fun whenWithAReactiveSubjectSwitchesBranches() {
        val shown =
            shownBothWays(
                "cf-when-subject",
                """
                import crow.runtime.*
                import crow.signals.*

                @Ui fun App(n: Signal<Int>, limit: Signal<Int>) {
                    when (n.value) {
                        0 -> Leaf("zero")
                        1, 2 -> Leaf("small")
                        limit.value -> Leaf("at the limit")
                        else -> Leaf("other")
                    }
                }

                fun run(): List<String> {
                    val log = mutableListOf<String>()
                    val n = signal(0)
                    val limit = signal(10)
                    root { invokeUi({ App(n, limit) }, Rec("root", log)) }
                    for (next in listOf(1, 2, 5, 10)) {
                        log += "--"
                        n.value = next
                        flush()
                    }
                    log += "--"
                    limit.value = 5 // a condition's own reads are tracked too
                    flush()
                    return log
                }
                """,
            )
        assertEquals(
            listOf("zero", "--", "small", "--", "--", "other", "--", "at the limit", "--", "other"),
            shown,
        )
    }

    // `when (val s = state.value) { is Loaded -> Screen(s.items) }`: the branch reads the subject
    // live, so a new value in the same branch updates it in place (its local state survives), and
    // a branch being left never sees a value of another type.
    @Test
    fun whenWithAReactiveSubjectGivesBranchesALiveSubject() {
        val app =
            """
            import crow.runtime.*
            import crow.signals.*

            sealed interface Step
            data class Phone(val number: String) : Step
            data class Code(val digits: Int) : Step
            data object Done : Step

            @Ui fun Live(text: String) {
                val scope = currentUiScope() as Rec
                renderEffect({ text }) { v, _ -> scope.log += scope.name + ":" + v }
                onCleanup { scope.log += "disposed " + scope.name }
            }

            @Ui fun App(step: Signal<Step>) {
                when (val s = step.value) {
                    is Phone -> Live("phone " + s.number)
                    is Code -> Live("code " + s.digits)
                    Done -> Leaf("done")
                }
            }

            fun run(): List<String> {
                val log = mutableListOf<String>()
                val step = signal<Step>(Phone("1"))
                root { invokeUi({ App(step) }, Rec("root", log)) }
                for (next in listOf(Phone("2"), Code(4), Code(5), Done)) {
                    log += "--"
                    step.value = next
                    flush()
                }
                return log
            }
            """
                .trimIndent()
        val result =
            TestCompiler.compile("cf-when-live", mapOf("Regions.kt" to REGIONS, "App.kt" to app))
                .assertOk()
        @Suppress("UNCHECKED_CAST") val log = result.call("AppKt", "run") as List<String>
        assertEquals(
            listOf(
                "clear root/0",
                "root/0:phone 1",
                "--",
                "root/0:phone 2",
                "--",
                "disposed root/0",
                "clear root/0",
                "root/0:code 4",
                "--",
                "root/0:code 5",
                "--",
                "disposed root/0",
                "clear root/0",
                "root/0:done",
            ),
            log,
        )
        val hot =
            TestCompiler.compile(
                    "cf-when-live-hot",
                    mapOf("Regions.kt" to REGIONS, "App.kt" to app),
                    hotReload = true,
                )
                .assertOk()
        @Suppress("UNCHECKED_CAST") val hotLog = hot.call("AppKt", "run") as List<String>
        assertEquals(
            log.filter { ':' in it }.map { it.substringAfter(':') },
            hotLog.filter { ':' in it && "disposed" !in it }.map { it.substringAfter(':') },
        )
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
