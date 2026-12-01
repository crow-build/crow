package crow.compiler

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A recording UiScope used by the compiled snippets: each scope has a name and a shared log. */
private const val RECORDER =
    """
import crow.runtime.*

class Rec(val name: String, val log: MutableList<String> = mutableListOf()) : UiScope {
    fun child(name: String) = Rec(name, log)

    // Branches emit into the same named scope, so logs read like static UI.
    override fun openRegion(): UiRegion = object : UiRegion {
        override val scope: UiScope = this@Rec
        override fun clear() {}
    }
}

fun rec(): Rec = currentUiScopeHolder ?: error("no scope")
var currentUiScopeHolder: Rec? = null
"""

class UiScopeLoweringTest {

    @Test
    fun scopeIsThreadedThroughUiFunctions() {
        val result =
            TestCompiler.compile(
                    "single",
                    mapOf(
                        "Recorder.kt" to RECORDER,
                        "App.kt" to
                            """
                            import crow.runtime.*

                            @Ui fun Leaf(text: String) {
                                val scope = currentUiScope() as Rec
                                scope.log += scope.name + ":" + text
                            }

                            @Ui fun App() {
                                Leaf("a")
                                Leaf("b")
                            }

                            fun run(): List<String> {
                                val root = Rec("root")
                                invokeUi({ App() }, root)
                                return root.log
                            }
                            """
                                .trimIndent(),
                    ),
                )
                .assertOk()
        assertEquals(listOf("root:a", "root:b"), result.call("AppKt", "run"))
    }

    @Test
    fun uiLambdasReceiveTheScopeTheirCallerChooses() {
        val result =
            TestCompiler.compile(
                    "lambdas",
                    mapOf(
                        "Recorder.kt" to RECORDER,
                        "App.kt" to
                            """
                            import crow.runtime.*

                            @Ui fun Leaf(text: String) {
                                val scope = currentUiScope() as Rec
                                scope.log += scope.name + ":" + text
                            }

                            // A container that runs its content in a child scope.
                            @Ui fun Group(name: String, content: @Ui () -> Unit) {
                                val parent = currentUiScope() as Rec
                                invokeUi(content, parent.child(name))
                            }

                            // A wrapper that just forwards its content.
                            @Ui fun Card(content: @Ui () -> Unit) {
                                Leaf("card")
                                Group("card-body", content)
                            }

                            @Ui fun App() {
                                Leaf("top")
                                Group("list") {
                                    Leaf("x")
                                    Card { Leaf("inside") }
                                }
                            }

                            fun run(): List<String> {
                                val root = Rec("root")
                                invokeUi({ App() }, root)
                                return root.log
                            }
                            """
                                .trimIndent(),
                    ),
                )
                .assertOk()
        assertEquals(
            listOf("root:top", "list:x", "list:card", "card-body:inside"),
            result.call("AppKt", "run"),
        )
    }

    // A UI lambda whose own parameter is a UI slot (a design system's `present = { kind, content ->
    // … }`):
    // the slot is lowered like a component's, as a default value and as an argument, and a lambda
    // passed to the slot when invoking it is a UI lambda. It once failed in the JVM's lambda
    // factory (Function0 is not convertible to Function1).
    @Test
    fun uiLambdasWithUiSlotParameters() {
        val result =
            TestCompiler.compile(
                    "slots",
                    mapOf(
                        "Recorder.kt" to RECORDER,
                        "App.kt" to
                            """
                            import crow.runtime.*

                            @Ui fun Leaf(text: String) {
                                val scope = currentUiScope() as Rec
                                scope.log += scope.name + ":" + text
                            }

                            @Ui fun Frame(@Once kind: String, @Once content: @Ui () -> Unit) {
                                Leaf("[" + kind)
                                content()
                                Leaf(kind + "]")
                            }

                            @Ui fun Host(
                                @Once present: @Ui (kind: String, content: @Ui () -> Unit) -> Unit = { _, content -> content() },
                            ) {
                                present("sheet") { Leaf("page") }
                            }

                            fun run(): List<String> {
                                val plain = Rec("root")
                                invokeUi({ Host() }, plain)
                                val framed = Rec("root")
                                invokeUi({ Host(present = { kind, content -> Frame(kind, content) }) }, framed)
                                return plain.log + framed.log
                            }
                            """
                                .trimIndent(),
                    ),
                )
                .assertOk()
        assertEquals(
            listOf("root:page", "root:[sheet", "root:page", "root:sheet]"),
            result.call("AppKt", "run"),
        )
    }

    @Test
    fun lambdasPassedToInlineFunctionsUseTheEnclosingScope() {
        val result =
            TestCompiler.compile(
                    "inline",
                    mapOf(
                        "Recorder.kt" to RECORDER,
                        "App.kt" to
                            """
                            import crow.runtime.*

                            @Ui fun Leaf(text: String) {
                                val scope = currentUiScope() as Rec
                                scope.log += scope.name + ":" + text
                            }

                            @Ui fun App(items: List<String>) {
                                repeat(2) { Leaf("r" + it) }
                                items.forEach { Leaf(it) }
                                for (i in items.indices) if (i == 0) Leaf("first")
                            }

                            fun run(): List<String> {
                                val scope = Rec("root")
                                // The `if` below is a reactive branch, which needs an owner.
                                crow.signals.root { invokeUi({ App(listOf("p", "q")) }, scope) }
                                return scope.log
                            }
                            """
                                .trimIndent(),
                    ),
                )
                .assertOk()
        assertEquals(
            listOf("root:r0", "root:r1", "root:p", "root:q", "root:first"),
            result.call("AppKt", "run"),
        )
    }

    @Test
    fun callsAcrossModulesUseTheTransformedSignatures() {
        val lib =
            TestCompiler.compile(
                    "lib",
                    mapOf(
                        "Recorder.kt" to RECORDER,
                        "Lib.kt" to
                            """
                            package lib
                            import crow.runtime.*
                            import Rec

                            @Ui fun Leaf(text: String) {
                                val scope = currentUiScope() as Rec
                                scope.log += scope.name + ":" + text
                            }

                            @Ui fun Group(name: String, content: @Ui () -> Unit) {
                                invokeUi(content, (currentUiScope() as Rec).child(name))
                            }

                            @Ui inline fun Inline(label: String, content: @Ui () -> Unit) {
                                Leaf("<" + label)
                                content()
                                Leaf(label + ">")
                            }
                            """
                                .trimIndent(),
                    ),
                )
                .assertOk()
        val app =
            TestCompiler.compile(
                    "app",
                    mapOf(
                        "App.kt" to
                            """
                            import crow.runtime.*
                            import lib.*

                            @Ui fun Screen() {
                                Leaf("title")
                                Group("body") {
                                    Inline("row") { Leaf("cell") }
                                }
                            }

                            fun run(): List<String> {
                                val root = Rec("root")
                                invokeUi({ Screen() }, root)
                                return root.log
                            }
                            """
                                .trimIndent()
                    ),
                    dependencies = listOf(lib),
                )
                .assertOk()
        assertEquals(
            listOf("root:title", "body:<row", "body:cell", "body:row>"),
            app.call("AppKt", "run"),
        )
    }

    @Test
    fun inlineContainersWithDefaultContentAcrossModules() {
        val lib =
            TestCompiler.compile(
                    "defaults-lib",
                    mapOf(
                        "Recorder.kt" to RECORDER,
                        "Lib.kt" to
                            """
                            package lib
                            import crow.runtime.*
                            import Rec

                            @Ui fun Leaf(text: String) {
                                val scope = currentUiScope() as Rec
                                scope.log += scope.name + ":" + text
                            }

                            @Ui inline fun Box(label: String, content: @Ui () -> Unit = { Leaf("default") }) {
                                Leaf("box " + label)
                                invokeUi(content, (currentUiScope() as Rec).child(label))
                            }
                            """
                                .trimIndent(),
                    ),
                )
                .assertOk()
        val app =
            TestCompiler.compile(
                    "defaults-app",
                    mapOf(
                        "App.kt" to
                            """
                            import crow.runtime.*
                            import lib.*

                            @Ui fun Screen() {
                                Box("a")
                                Box("b") { Leaf("given") }
                            }

                            fun run(): List<String> {
                                val root = Rec("root")
                                invokeUi({ Screen() }, root)
                                return root.log
                            }
                            """
                                .trimIndent()
                    ),
                    dependencies = listOf(lib),
                )
                .assertOk()
        assertEquals(
            listOf("root:box a", "a:default", "root:box b", "b:given"),
            app.call("AppKt", "run"),
        )
    }

    @Test
    fun protectedAbstractUiMethodOverriddenAcrossModules() {
        val lib =
            TestCompiler.compile(
                    "override-lib",
                    mapOf(
                        "Recorder.kt" to RECORDER,
                        "BaseHost.kt" to
                            """
                            package lib
                            import crow.runtime.*
                            import Rec

                            @Ui fun Emit(text: String) {
                                val scope = currentUiScope() as Rec
                                scope.log += scope.name + ":" + text
                            }

                            abstract class BaseHost {
                                @Ui protected abstract fun Content()

                                @Ui protected open fun Footer(label: String) {
                                    Emit("base-footer:" + label)
                                }

                                fun mount(scope: Rec) {
                                    invokeUi({
                                        Content()
                                        Footer("ok")
                                    }, scope)
                                }
                            }
                            """
                                .trimIndent(),
                    ),
                )
                .assertOk()
        val app =
            TestCompiler.compile(
                    "override-app",
                    mapOf(
                        "AppHost.kt" to
                            """
                            package app
                            import crow.runtime.*
                            import lib.*
                            import Rec

                            class ConcreteHost : BaseHost() {
                                @Ui override fun Content() {
                                    Emit("concrete")
                                }

                                @Ui override fun Footer(label: String) {
                                    super.Footer(label)
                                    Emit("child-footer:" + label)
                                }
                            }

                            fun run(): List<String> {
                                val root = Rec("root")
                                ConcreteHost().mount(root)
                                return root.log
                            }
                            """
                                .trimIndent()
                    ),
                    dependencies = listOf(lib),
                )
                .assertOk()
        assertEquals(
            listOf("root:concrete", "root:base-footer:ok", "root:child-footer:ok"),
            app.call("app.AppHostKt", "run"),
        )
    }

    @Test
    fun uiCallsFromNonUiCodeAreRejected() {
        val result =
            TestCompiler.compile(
                "rejected",
                mapOf(
                    "App.kt" to
                        """
                        import crow.runtime.*

                        @Ui fun Leaf(text: String) {}

                        fun notUi() {
                            Leaf("x")
                        }
                        """
                            .trimIndent()
                ),
            )
        assertFalse(result.ok)
        assertTrue("outside a @Ui function" in result.messages, result.messages)
    }
}
