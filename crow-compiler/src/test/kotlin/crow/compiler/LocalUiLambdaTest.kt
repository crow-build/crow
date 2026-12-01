package crow.compiler

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * `@Ui` lambdas held in local `val` and `var` variables: direct invocation, passing to `@Ui` slots
 * (including inline and cross-module slots), capturing in other `@Ui` lambdas, choosing through
 * `if`/`when`/elvis, parameterized `@Ui` locals, reactive updates, and rejection from non-`@Ui`
 * contexts.
 */
class LocalUiLambdaTest {

    private val harness =
        """
        import crow.runtime.*
        import crow.signals.*

        class Rec(val name: String, val log: MutableList<String> = mutableListOf()) : UiScope {
            fun child(name: String) = Rec(name, log)

            override fun openRegion(): UiRegion = object : UiRegion {
                override val scope: UiScope = this@Rec
                override fun clear() {}
            }
        }

        @Ui fun Label(text: String) {
            val rec = currentUiScope() as Rec
            val live = liveProp(text)
            if (live == null) rec.log += rec.name + ":" + untrack { text }
            else renderEffect({ live.get() }) { v, _ -> rec.log += rec.name + ":" + v }
        }

        @Ui fun Card(content: @Ui () -> Unit) {
            invokeUi(content, (currentUiScope() as Rec).child("card"))
        }

        @Ui inline fun Box(content: @Ui () -> Unit) {
            invokeUi(content, (currentUiScope() as Rec).child("box"))
        }

        @Ui fun Slot(action: (@Ui () -> Unit)? = null) {
            if (action != null) action()
        }
        """
            .trimIndent()

    @Test
    fun localValPassedToSlotsInvokedDirectlyAndCaptured() {
        val result =
            TestCompiler.compile(
                    "local-val-uses",
                    mapOf(
                        "Harness.kt" to harness,
                        "App.kt" to
                            """
                            import crow.runtime.*
                            import crow.signals.*

                            typealias UiBlock = @Ui () -> Unit

                            @Ui fun Screen() {
                                val content: @Ui () -> Unit = { Label("hi") }
                                val aliased: UiBlock = { Label("alias") }
                                val nested: @Ui () -> Unit = {
                                    val inner: @Ui () -> Unit = { Label("inner") }
                                    inner()
                                }
                                // Direct invocation
                                content()
                                // Passed directly to non-inline and inline @Ui slots
                                Card(content = content)
                                Box(content = content)
                                // Captured by another @Ui lambda (inline and non-inline)
                                Box { content() }
                                Card { content() }
                                // Typealias and nested local @Ui val
                                aliased()
                                nested()
                            }

                            fun run(): List<String> {
                                val root = Rec("root")
                                root { invokeUi({ Screen() }, root) }
                                return root.log
                            }
                            """
                                .trimIndent(),
                    ),
                )
                .assertOk()
        assertEquals(
            listOf("root:hi", "card:hi", "box:hi", "box:hi", "card:hi", "root:alias", "root:inner"),
            result.call("AppKt", "run"),
        )
    }

    @Test
    fun localVarSupportsReassignmentUninitNullableAndCapture() {
        val result =
            TestCompiler.compile(
                    "local-var-uses",
                    mapOf(
                        "Harness.kt" to harness,
                        "App.kt" to
                            """
                            import crow.runtime.*
                            import crow.signals.*

                            @Ui fun Screen(@Once flag: Boolean) {
                                var current: @Ui () -> Unit = { Label("first") }
                                current()
                                current = { Label("second") }
                                Card(content = current)
                                Box { current() }

                                var deferred: @Ui () -> Unit
                                if (flag) {
                                    deferred = { Label("deferred-true") }
                                } else {
                                    deferred = { Label("deferred-false") }
                                }
                                deferred()

                                var opt: (@Ui () -> Unit)? = null
                                opt?.invoke()
                                Slot(action = opt)
                                if (flag) {
                                    opt = { Label("opt-set") }
                                }
                                opt?.invoke()
                                if (opt != null) opt()
                                Slot(action = opt)
                                if (flag) {
                                    Card(content = opt!!)
                                    opt!!()
                                    val unwrapped: @Ui () -> Unit = opt!!
                                    unwrapped()
                                }

                                var branched: @Ui () -> Unit = { Label("init") }
                                branched = if (flag) { { Label("var-if") } } else { { Label("var-else") } }
                                branched()
                            }

                            fun run(): List<String> {
                                val root = Rec("root")
                                root {
                                    invokeUi({
                                        Screen(true)
                                        Screen(false)
                                    }, root)
                                }
                                return root.log
                            }
                            """
                                .trimIndent(),
                    ),
                )
                .assertOk()
        assertEquals(
            listOf(
                "root:first",
                "card:second",
                "box:second",
                "root:deferred-true",
                "root:opt-set",
                "root:opt-set",
                "root:opt-set",
                "card:opt-set",
                "root:opt-set",
                "root:opt-set",
                "root:var-if",
                "root:first",
                "card:second",
                "box:second",
                "root:deferred-false",
                "root:var-else",
            ),
            result.call("AppKt", "run"),
        )
    }

    @Test
    fun assigningUiLambdaInsideIfDoesNotLowerIfToReactiveUiIf() {
        val result =
            TestCompiler.compile(
                    "local-var-assign-in-if",
                    mapOf(
                        "Harness.kt" to harness,
                        "App.kt" to
                            """
                            @file:OptIn(crow.signals.SignalInspection::class)
                            import crow.runtime.*
                            import crow.signals.*

                            @Ui fun Screen(flag: Signal<Boolean>) {
                                var picked: @Ui () -> Unit = { Label("default") }
                                if (flag.value) {
                                    picked = { Label("picked") }
                                }
                                picked()
                            }

                            fun run(): List<String> {
                                val root = Rec("root")
                                val flag = signal(true)
                                root {
                                    invokeUi({ Screen(flag) }, root)
                                    root.log += "subs:" + subscriberCount(flag)
                                }
                                return root.log
                            }
                            """
                                .trimIndent(),
                    ),
                )
                .assertOk()
        assertEquals(listOf("root:picked", "subs:0"), result.call("AppKt", "run"))
    }

    /**
     * The lambda-value change in `containsUiCall` must still look inside inline lambdas: UI built
     * only in `repeat { }` under a reactive `if` makes that `if` reactive.
     */
    @Test
    fun uiInsideAnInlineLambdaStillMakesAnIfReactive() {
        val result =
            TestCompiler.compile(
                    "inline-lambda-in-reactive-if",
                    mapOf(
                        "Harness.kt" to harness,
                        "App.kt" to
                            """
                            import crow.runtime.*
                            import crow.signals.*

                            @Ui fun Screen(flag: Signal<Boolean>) {
                                if (flag.value) {
                                    repeat(2) { i -> Label("row" + i) }
                                }
                            }

                            fun run(): List<String> {
                                val root = Rec("root")
                                val flag = signal(false)
                                root { invokeUi({ Screen(flag) }, root) }
                                root.log += "--on--"
                                flag.value = true
                                flush()
                                return root.log
                            }
                            """
                                .trimIndent(),
                    ),
                )
                .assertOk()
        assertEquals(listOf("--on--", "root:row0", "root:row1"), result.call("AppKt", "run"))
    }

    @Test
    fun localValChosenThroughIfWhenAndElvis() {
        val result =
            TestCompiler.compile(
                    "local-val-branches",
                    mapOf(
                        "Harness.kt" to harness,
                        "App.kt" to
                            """
                            import crow.runtime.*
                            import crow.signals.*

                            @Ui fun ViaBranches(@Once flag: Boolean, @Once n: Int, given: (@Ui () -> Unit)? = null) {
                                val viaIf: @Ui () -> Unit = if (flag) { { Label("if-a") } } else { { Label("if-b") } }
                                viaIf()

                                val viaWhen: @Ui () -> Unit = when (n) {
                                    0 -> { { Label("when-0") } }
                                    else -> { { Label("when-other") } }
                                }
                                Card(content = viaWhen)

                                val viaElvis: @Ui () -> Unit = given ?: { Label("elvis-fallback") }
                                viaElvis()

                                val maybe: (@Ui () -> Unit)? = if (flag) { { Label("maybe-hit") } } else null
                                val resolved: @Ui () -> Unit = maybe ?: { Label("maybe-miss") }
                                resolved()

                                val a: @Ui () -> Unit = { Label("direct-a") }
                                val b: @Ui () -> Unit = { Label("direct-b") }
                                (if (flag) a else b)()
                                (maybe ?: { Label("direct-elvis") })()
                            }

                            fun run(): List<String> {
                                val root = Rec("root")
                                root {
                                    invokeUi({
                                        ViaBranches(true, 0, null)
                                        ViaBranches(false, 1) { Label("given") }
                                    }, root)
                                }
                                return root.log
                            }
                            """
                                .trimIndent(),
                    ),
                )
                .assertOk()
        assertEquals(
            listOf(
                "root:if-a",
                "card:when-0",
                "root:elvis-fallback",
                "root:maybe-hit",
                "root:direct-a",
                "root:maybe-hit",
                "root:if-b",
                "card:when-other",
                "root:given",
                "root:maybe-miss",
                "root:direct-b",
                "root:direct-elvis",
            ),
            result.call("AppKt", "run"),
        )
    }

    @Test
    fun localUiLambdaWithParametersAndReactiveUpdatesDoesNotRecompose() {
        val result =
            TestCompiler.compile(
                    "local-val-params",
                    mapOf(
                        "Harness.kt" to harness,
                        "App.kt" to
                            """
                            import crow.runtime.*
                            import crow.signals.*

                            var bodyRuns = 0

                            @Ui fun Screen(external: Signal<String>, flag: Signal<Boolean>) {
                                var count by signal(1)
                                val row: @Ui (String) -> Unit = { label ->
                                    bodyRuns++
                                    Label("row:" + label)
                                }
                                val onceRow: @Ui (@Once String) -> Unit = { label ->
                                    Label("once:" + label)
                                }
                                val framed: @Ui (String, @Ui () -> Unit) -> Unit = { tag, body ->
                                    Label("open:" + tag)
                                    body()
                                }
                                val ext: @Ui String.() -> Unit = { Label("ext:" + this) }
                                val localRead: @Ui () -> Unit = {
                                    bodyRuns++
                                    Label("local:" + count)
                                }
                                val onBump = { count = 2 }

                                row("static")
                                row(external.value)
                                onceRow(external.value)
                                framed("box", if (flag.value.let { true }) { { Label("slot-arg") } } else { { Label("never") } })
                                "hello".ext()
                                localRead()

                                // Local @Ui val declared inside a reactive if must trigger uiIf lowering.
                                if (flag.value) {
                                    val inside: @Ui () -> Unit = { Label("inside:" + external.value) }
                                    inside()
                                }
                                // Bump local state after mount via a side channel.
                                bumpFn = onBump
                            }

                            var bumpFn: (() -> Unit)? = null

                            fun run(): List<String> {
                                bodyRuns = 0
                                val root = Rec("root")
                                val ext = signal("v1")
                                val flag = signal(false)
                                root { invokeUi({ Screen(ext, flag) }, root) }
                                val runsAfterMount = bodyRuns
                                root.log += "--update--"
                                ext.value = "v2"
                                bumpFn!!.invoke()
                                flush()
                                root.log += "--toggle-on--"
                                flag.value = true
                                flush()
                                root.log += "--update-while-on--"
                                ext.value = "v3"
                                flush()
                                root.log += "--toggle-off--"
                                flag.value = false
                                flush()
                                root.log += "runs:" + runsAfterMount + "->" + bodyRuns
                                return root.log
                            }
                            """
                                .trimIndent(),
                    ),
                )
                .assertOk()
        assertEquals(
            listOf(
                "root:row:static",
                "root:row:v1",
                "root:once:v1",
                "root:open:box",
                "root:slot-arg",
                "root:ext:hello",
                "root:local:1",
                "--update--",
                "root:row:v2",
                "root:local:2",
                "--toggle-on--",
                "root:inside:v2",
                "--update-while-on--",
                "root:row:v3",
                "root:inside:v3",
                "--toggle-off--",
                "runs:3->3",
            ),
            result.call("AppKt", "run"),
        )
    }

    @Test
    fun localValPassedToCrossModuleInlineAndNonInlineSlots() {
        val lib =
            TestCompiler.compile(
                    "local-val-lib",
                    mapOf(
                        "Harness.kt" to harness,
                        "Lib.kt" to
                            """
                            package lib
                            import crow.runtime.*
                            import Rec

                            @Ui fun LibCard(content: @Ui () -> Unit) {
                                invokeUi(content, (currentUiScope() as Rec).child("lib-card"))
                            }

                            @Ui inline fun LibBox(content: @Ui () -> Unit) {
                                invokeUi(content, (currentUiScope() as Rec).child("lib-box"))
                            }
                            """
                                .trimIndent(),
                    ),
                )
                .assertOk()
        val app =
            TestCompiler.compile(
                    "local-val-app",
                    mapOf(
                        "App.kt" to
                            """
                            import crow.runtime.*
                            import crow.signals.*
                            import lib.*

                            @Ui fun Screen() {
                                val content: @Ui () -> Unit = { Label("cross") }
                                LibCard(content = content)
                                LibBox(content = content)
                                LibBox { content() }
                            }

                            fun run(): List<String> {
                                val root = Rec("root")
                                root { invokeUi({ Screen() }, root) }
                                return root.log
                            }
                            """
                                .trimIndent()
                    ),
                    dependencies = listOf(lib),
                )
                .assertOk()
        assertEquals(
            listOf("lib-card:cross", "lib-box:cross", "lib-box:cross"),
            app.call("AppKt", "run"),
        )
    }

    @Test
    fun invokingUiLocalFromNonUiFunctionIsCompileError() {
        val result =
            TestCompiler.compile(
                "local-val-non-ui-fn",
                mapOf(
                    "Harness.kt" to harness,
                    "App.kt" to
                        """
                        import crow.runtime.*

                        fun notUi() {
                            val content: @Ui () -> Unit = { Label("x") }
                            content()
                        }
                        """
                            .trimIndent(),
                ),
            )
        assertFalse(result.ok)
        assertTrue("outside a @Ui function or @Ui lambda" in result.messages, result.messages)
    }

    @Test
    fun invokingUiLocalFromNonUiLambdaIsCompileError() {
        val result =
            TestCompiler.compile(
                "local-val-non-ui-lambda",
                mapOf(
                    "Harness.kt" to harness,
                    "App.kt" to
                        """
                        import crow.runtime.*

                        @Ui fun Screen() {
                            val content: @Ui () -> Unit = { Label("x") }
                            val handler: () -> Unit = { content() }
                            handler()
                        }
                        """
                            .trimIndent(),
                ),
            )
        assertFalse(result.ok)
        assertTrue("outside a @Ui function or @Ui lambda" in result.messages, result.messages)
    }
}
