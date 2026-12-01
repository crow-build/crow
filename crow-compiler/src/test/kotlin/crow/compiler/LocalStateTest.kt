package crow.compiler

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Recording UI: labels and dots bind live values; buttons register their handlers. */
private const val PRELUDE =
    """
import crow.runtime.*
import crow.signals.*

class Rec(val log: MutableList<String>) : UiScope {
    val clicks = HashMap<String, () -> Unit>()
    override fun openRegion(): UiRegion = object : UiRegion {
        override val scope: UiScope = this@Rec
        override fun clear() { log += "clear" }
    }
    fun click(id: String) { clicks.getValue(id)() }
}

class Sink(val log: MutableList<String>, val id: String) : Bindable<String>, IntBindable {
    override fun apply(slot: Int, value: String) { log += id + "=" + value }
    override fun applyInt(slot: Int, value: Int) { log += id + "=#" + value }
}

@Ui fun Label(@Once id: String, text: String) {
    val rec = currentUiScope() as Rec
    val live = liveProp(text)
    if (live != null) bind(live, Sink(rec.log, id)) else rec.log += id + "=" + untrack { text }
}

@Ui fun Dot(@Once id: String, color: Int) {
    val rec = currentUiScope() as Rec
    val live = liveIntProp(color)
    if (live != null) bindInt(live, Sink(rec.log, id)) else rec.log += id + "=#" + untrack { color }
}

@Ui fun Button(@Once id: String, onClick: () -> Unit) {
    (currentUiScope() as Rec).clicks[id] = onClick
}
"""

/** RFC §6.3: component-local state compiled into a LocalGraph, with fused bindings. */
class LocalStateTest {

    private fun compile(name: String, app: String) =
        TestCompiler.compile(name, mapOf("Prelude.kt" to PRELUDE, "App.kt" to app)).assertOk()

    @Suppress("UNCHECKED_CAST")
    private fun run(result: TestCompiler.Result) = result.call("AppKt", "run") as List<String>

    private fun javap(result: TestCompiler.Result, cls: String): String {
        val process =
            ProcessBuilder("javap", "-c", "-p", "-cp", result.outDir.absolutePath, cls)
                .redirectErrorStream(true)
                .start()
        return process.inputStream.bufferedReader().readText()
    }

    @Test
    fun localStateBecomesFieldsAndBindingsAreFused() {
        val result =
            compile(
                "local-fused",
                """
                import crow.runtime.*
                import crow.signals.*

                @Ui fun Row() {
                    var count by signal(0)
                    var liked by signal(false)
                    Label("text", "${'$'}count likes")
                    Dot("dot", if (liked) 1 else 2)
                    Button("inc") { count++ }
                    Button("like") { liked = !liked }
                }

                fun run(): List<String> {
                    val log = mutableListOf<String>()
                    val rec = Rec(log)
                    root { invokeUi({ Row() }, rec) }
                    log += "--"
                    rec.click("inc")
                    rec.click("inc")
                    flush()
                    log += "--"
                    rec.click("like")
                    flush()
                    log += "--"
                    rec.click("like")
                    rec.click("like") // back and forth in one batch: one update, same value as shown
                    flush()
                    return log
                }
                """
                    .trimIndent(),
            )
        assertEquals(
            listOf("text=0 likes", "dot=#2", "--", "text=2 likes", "--", "dot=#1", "--", "dot=#1"),
            run(result),
        )
        val row =
            javap(result, "AppKt")
                .substringAfter("void Row(")
                .substringBefore("public static final")
        assertFalse("crow/signals/ApiKt.signal" in row, "no signal objects for local state\n$row")
        assertTrue(
            "LocalRefSlot" in row && "LocalIntSlot" in row,
            "fused values are passed as local slots\n$row",
        )
    }

    @Test
    fun localsTheLoweringCannotProveSafeKeepWorking() {
        val result =
            compile(
                "local-fallbacks",
                """
                import crow.runtime.*
                import crow.signals.*

                @Ui fun Row(prefix: String) {
                    val rec = currentUiScope() as Rec
                    var a by signal(0) // read in an if condition (a tracked selector)
                    var b by signal(0) // read in an effect
                    var c by signal(0) // read in an argument mixed with a prop
                    var d by signal(0) // fused, but bound inside a branch that unmounts
                    if (a > 0) Label("branch", "d=${'$'}d")
                    effect({ b }) { v, _ -> rec.log += "effect b=${'$'}v" }
                    Label("mixed", prefix + c)
                    Button("a") { a++ }
                    Button("a0") { a = 0 }
                    Button("b") { b++ }
                    Button("c") { c++ }
                    Button("d") { d++ }
                }

                fun run(): List<String> {
                    val log = mutableListOf<String>()
                    val rec = Rec(log)
                    val prefix = signal("p")
                    root { invokeUi({ Row(prefix.value) }, rec) }
                    flush()
                    for (id in listOf("a", "d", "b", "c", "a0", "d")) {
                        log += "--" + id
                        rec.click(id)
                        flush()
                    }
                    return log
                }
                """
                    .trimIndent(),
            )
        assertEquals(
            listOf(
                "clear",
                "mixed=p0",
                "effect b=0",
                "--a",
                "clear",
                "branch=d=0",
                "--d",
                "branch=d=1",
                "--b",
                "effect b=1",
                "--c",
                "mixed=p1",
                "--a0",
                "clear",
                "--d", // the branch's binding went with the branch
            ),
            run(result),
        )
    }

    @Test
    fun fusedValuesCanUseValsDeclaredAfterTheState() {
        val result =
            compile(
                "local-later-val",
                """
                import crow.runtime.*
                import crow.signals.*

                @Ui fun Row() {
                    var n by signal(1)
                    val unit = " items"
                    Label("t", "${'$'}n${'$'}unit")
                    Button("inc") { n++ }
                }

                fun run(): List<String> {
                    val log = mutableListOf<String>()
                    val rec = Rec(log)
                    root { invokeUi({ Row() }, rec) }
                    rec.click("inc")
                    flush()
                    return log
                }
                """
                    .trimIndent(),
            )
        assertEquals(listOf("t=1 items", "t=2 items"), run(result))
    }

    @Test
    fun eachInstanceHasItsOwnState() {
        val result =
            compile(
                "local-instances",
                """
                import crow.runtime.*
                import crow.signals.*

                @Ui fun Counter(@Once id: String) {
                    var n by signal(0)
                    Label(id, "${'$'}id=${'$'}n")
                    Button(id) { n += 10 }
                }

                fun run(): List<String> {
                    val log = mutableListOf<String>()
                    val rec = Rec(log)
                    root { invokeUi({ Counter("x"); Counter("y") }, rec) }
                    rec.click("y")
                    flush()
                    return log
                }
                """
                    .trimIndent(),
            )
        assertEquals(listOf("x=x=0", "y=y=0", "y=y=10"), run(result))
    }

    @Test
    fun aChildReadingAFusedValueInTrackedCodeStaysLive() {
        // Gemini's hole 1: the fused value reaches a child that reads it in its own derived value
        // and condition; a plain field read there would never update.
        val result =
            compile(
                "local-child-tracked",
                """
                import crow.runtime.*
                import crow.signals.*

                @Ui fun Shout(text: String) {
                    val upper by { text.uppercase() }
                    Label("upper", upper)
                    if (text.length > 7) Label("long", "yes")
                }

                @Ui fun Row() {
                    var n by signal(1)
                    Shout("n is ${'$'}n")
                    Button("inc") { n += 100 }
                }

                fun run(): List<String> {
                    val log = mutableListOf<String>()
                    val rec = Rec(log)
                    root { invokeUi({ Row() }, rec) }
                    rec.click("inc")
                    flush()
                    return log
                }
                """
                    .trimIndent(),
            )
        assertEquals(
            listOf("upper=N IS 1", "clear", "upper=N IS 101", "clear", "long=yes"),
            run(result),
        )
    }

    @Test
    fun localWritesInsideAnActionAreStagedAndRolledBack() {
        val result =
            compile(
                "local-action",
                """
                import kotlinx.coroutines.CompletableDeferred
                import crow.runtime.*
                import crow.signals.*

                val gate = CompletableDeferred<Boolean>()
                var seenInside = -1

                @Ui fun Row() {
                    var n by signal(0)
                    val save = action { _: Unit ->
                        n = 5
                        seenInside = n           // reads its own staged write
                        if (!gate.await()) error("rejected")
                    }
                    Label("n", "n=${'$'}n")
                    Button("save") { save(Unit) }
                }

                fun run(): List<String> {
                    val log = mutableListOf<String>()
                    val rec = Rec(log)
                    root { invokeUi({ Row() }, rec) }
                    rec.click("save")
                    flush()
                    log += "inside=${'$'}seenInside"
                    gate.complete(false)
                    flush()
                    return log
                }
                """
                    .trimIndent(),
            )
        assertEquals(listOf("n=n=0", "inside=5"), run(result)) // staged, never shown, rolled back
    }
}
