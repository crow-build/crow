package crow.compiler

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A miniature of Crow UI's binding-fusion contract: a leaf with a leaf variant, a bound applier, a
 * once-container.
 */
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
class Env
class Node(val log: MutableList<String>, val name: String) : Bindable<String>, IntBindable {
    var edges = 0
    override fun apply(slot: Int, value: String) { log += name + "=" + value }
    override fun applyInt(slot: Int, value: Int) { log += name + "=#" + value }
}

@Props open class Mod internal constructor(val outer: Mod?) {
    companion object : Mod(null)
    open fun applySelf(n: Node, env: Env) {}
    fun applyTo(n: Node, env: Env) { outer?.applyTo(n, env); applySelf(n, env) }
}
class TintMod(outer: Mod, val color: Int, val live: IntProp?) : Mod(outer) {
    override fun applySelf(n: Node, env: Env) = tintWith(n, color, live)
}
@Props @IntrinsicModifier("fuseTint") fun Mod.tint(color: Int): Mod = TintMod(this, color, liveIntProp(color))
@Props fun fuseTint(@Once n: Node, @Once env: Env, @BoundTo(1) color: Int) = tintWith(n, color, liveIntProp(color))
fun tintWith(n: Node, color: Int, live: IntProp?) { if (live != null) bindInt(live, n, 1) else n.log += n.name + "=#" + color }

/** An applier that names its binding's target: the first tint is the node's, a later one its own. */
class EdgeMod(outer: Mod, val color: Int, val live: IntProp?) : Mod(outer) {
    override fun applySelf(n: Node, env: Env) { edgeWith(n, color, live) }
}
@Props @IntrinsicModifier("fuseEdge") fun Mod.edge(color: Int): Mod = EdgeMod(this, color, liveIntProp(color))
@Props fun fuseEdge(@Once n: Node, @Once env: Env, @BoundTo(2) color: Int): IntBindable = edgeWith(n, color, liveIntProp(color))
fun edgeWith(n: Node, color: Int, live: IntProp?): IntBindable {
    val target = if (n.edges++ == 0) n else Node(n.log, n.name + "/" + n.edges)
    if (live != null) bindInt(live, target, 2) else n.log += target.name + "=#" + color
    return target
}

@Ui @LeafVariant("LabelLeaf")
fun Label(@Once name: String, @BoundTo(0) text: String, @Once mod: Mod = Mod) {
    val rec = currentUiScope() as Rec
    val node = Node(rec.log, name)
    val live = liveProp(text)
    if (live != null) bind(live, node) else rec.log += name + "=" + untrack { text }
    mod.applyTo(node, Env())
}

fun LabelLeaf(scope: UiScope, name: String, text: String, mod: Mod = Mod, @FusedModifiers fused: (Node, Env) -> Unit = { _, _ -> }): Node {
    val rec = scope as Rec
    val node = Node(rec.log, name)
    rec.log += name + "=" + text
    mod.applyTo(node, Env())
    fused(node, Env())
    return node
}

@Ui inline fun Col(@OnceContent content: @Ui () -> Unit) { content() }
inline fun twice(b: () -> Unit) { b(); b() }

@Ui fun Button(@Once id: String, onClick: () -> Unit) { (currentUiScope() as Rec).clicks[id] = onClick }
"""

/** RFC §6.4: bindings fused all the way into the component's compiled graph. */
class BindingFusionTest {

    private fun compile(name: String, app: String) =
        TestCompiler.compile(name, mapOf("Prelude.kt" to PRELUDE, "App.kt" to app)).assertOk()

    private fun javap(result: TestCompiler.Result, cls: String): String {
        val process =
            ProcessBuilder("javap", "-c", "-p", "-cp", result.outDir.absolutePath, cls)
                .redirectErrorStream(true)
                .start()
        return process.inputStream.bufferedReader().readText()
    }

    @Test
    fun anApplierThatReturnsABindableIsBoundThroughWhatItReturns() {
        val result =
            compile(
                "bind-returned-target",
                """
                import crow.runtime.*
                import crow.signals.*

                @Ui fun Row(mod: Mod) {
                    var on by signal(false)
                    Label("a", "on=${'$'}on", Mod.edge(if (on) 1 else 2).edge(if (on) 3 else 4))
                    Label("b", "on=${'$'}on", mod.edge(if (on) 5 else 6))
                    Button("on") { on = true }
                }

                fun run(): List<String> {
                    val log = mutableListOf<String>()
                    val rec = Rec(log)
                    root { invokeUi({ Row(Mod.edge(9)) }, rec) }
                    log += "--"
                    rec.click("on")
                    flush()
                    return log
                }
                """,
            )
        @Suppress("UNCHECKED_CAST") // run() is declared above
        val log = result.call("AppKt", "run") as List<String>
        assertEquals(
            listOf("a/2=#3", "a=#1", "a=on=true", "b/2=#5", "b=on=true"),
            log.dropWhile { it != "--" }.drop(1).sorted(),
        )
        val graph = javap(result, "AppKt\$Row\$Local")
        assertTrue("IntBindable.applyInt" in graph, "bound by the graph\n$graph")
    }

    @Test
    fun onceCallSitesAreBoundDirectlyByTheGraph() {
        val result =
            compile(
                "bind-direct",
                """
                import crow.runtime.*
                import crow.signals.*

                @Ui fun Row() {
                    var count by signal(0)
                    var liked by signal(false)
                    Label("top", "${'$'}count likes")
                    Col {
                        Label("nested", "n=${'$'}count", Mod.tint(if (liked) 1 else 2))
                    }
                    Button("inc") { count++ }
                    Button("like") { liked = !liked }
                }

                fun run(): List<String> {
                    val log = mutableListOf<String>()
                    val rec = Rec(log)
                    root { invokeUi({ Row() }, rec) }
                    log += "--"
                    rec.click("inc")
                    flush()
                    log += "--"
                    rec.click("like")
                    flush()
                    return log
                }
                """
                    .trimIndent(),
            )
        assertEquals(
            listOf(
                "top=0 likes",
                "nested=n=0",
                "nested=#2",
                "--",
                "top=1 likes",
                "nested=n=1",
                "--",
                "nested=#1",
            ),
            result.call("AppKt", "run"),
        )
        val row =
            javap(result, "AppKt")
                .substringAfter("void Row(")
                .substringBefore("public static final")
        assertFalse("LocalRefSlot" in row || "LocalIntSlot" in row, "no slot objects\n$row")
        val graph = javap(result, "AppKt\$Row\$Local")
        assertFalse(
            " ref(int)" in graph || " int(int)" in graph || "maskOf" in graph,
            "no table dispatch\n$graph",
        )
        assertTrue("void update(long)" in graph, graph)
    }

    @Test
    fun callSitesThatMayRunMoreThanOnceOrUnmountKeepWorking() {
        val result =
            compile(
                "bind-fallbacks",
                """
                import crow.runtime.*
                import crow.signals.*

                @Ui fun Row() {
                    var count by signal(0)
                    var show by signal(true)
                    repeat(2) { i -> Label("rep" + i, "${'$'}count") }
                    twice { Label("twice", "${'$'}count") }
                    for (i in 0 until 1) Label("loop", "${'$'}count")
                    if (show) Label("branch", "${'$'}count")
                    Label("direct", "${'$'}count")
                    Button("inc") { count++ }
                    Button("hide") { show = false }
                }

                fun run(): List<String> {
                    val log = mutableListOf<String>()
                    val rec = Rec(log)
                    root { invokeUi({ Row() }, rec) }
                    log.clear()
                    rec.click("inc")
                    flush()
                    log += "--"
                    rec.click("hide")
                    rec.click("inc")
                    flush()
                    return log
                }
                """
                    .trimIndent(),
            )
        // Every mounted node updates. (Known: when a branch unmounts in the same flush as a write,
        // its fused binding, applied by the graph's update before render effects, sets the value
        // once more before the branch clears; the node is gone before anything is drawn.)
        assertEquals(
            listOf(
                "rep0=1",
                "rep1=1",
                "twice=1",
                "twice=1",
                "loop=1",
                "branch=1",
                "direct=1",
                "--",
                "rep0=2",
                "rep1=2",
                "twice=2",
                "twice=2",
                "loop=2",
                "branch=2",
                "direct=2",
                "clear",
            ),
            result.call("AppKt", "run"),
        )
    }

    @Test
    fun aMountThatThrowsHalfwayLeavesNoBrokenUpdate() {
        val result =
            compile(
                "bind-partial",
                """
                import crow.runtime.*
                import crow.signals.*

                var crash = true
                fun maybeCrash() { if (crash) error("boom") }

                @Ui fun Row() {
                    var n by signal(0)
                    Button("inc") { n++ }
                    Label("first", "${'$'}n")
                    maybeCrash()
                    Label("second", "${'$'}n")
                }

                fun run(): List<String> {
                    val log = mutableListOf<String>()
                    val rec = Rec(log)
                    try { root { invokeUi({ Row() }, rec) } } catch (e: IllegalStateException) { log += "caught " + e.message }
                    rec.click("inc")
                    flush() // the graph's second target was never set: it must be skipped, not crash
                    return log
                }
                """
                    .trimIndent(),
            )
        assertEquals(listOf("first=0", "caught boom", "first=1"), result.call("AppKt", "run"))
    }

    @Test
    fun staticLeafWithFusableModifiersUsesInlineVariantAndSkipsModifierAllocation() {
        val result =
            compile(
                "static-leaf-fusion",
                """
                import crow.runtime.*
                import crow.signals.*

                @Ui @LeafVariant("InlineLabelLeaf")
                fun InlineLabel(
                    @Once name: String,
                    @BoundTo(0) text: String,
                    @Once mod: Mod = Mod,
                    extra: Int = 0,
                ) {
                    val rec = currentUiScope() as Rec
                    val node = Node(rec.log, name)
                    val live = liveProp(text)
                    val liveExtra = liveIntProp(extra)
                    if (live != null) bind(live, node) else rec.log += name + "=" + text
                    if (liveExtra != null) {
                        renderEffect({ liveExtra.get() }) { v, _ -> rec.log += name + ":e=" + v }
                    } else if (extra != 0) {
                        rec.log += name + ":e=" + extra
                    }
                    mod.applyTo(node, Env())
                }

                inline fun InlineLabelLeaf(
                    scope: UiScope,
                    name: String,
                    text: String,
                    mod: Mod = Mod,
                    extra: Int = 0,
                    @FusedModifiers fused: (Node, Env) -> Unit = { _, _ -> },
                ): Node {
                    val rec = scope as Rec
                    val node = Node(rec.log, name)
                    rec.log += name + "=" + text
                    if (extra != 0) rec.log += name + ":e=" + extra
                    mod.applyTo(node, Env())
                    fused(node, Env())
                    return node
                }

                @Ui fun Screen(dynamicProp: String) {
                    var flag by signal(false)
                    var extraSig by signal(10)
                    // Static text inside a loop with fusable modifier -> fuses via InlineLabelLeaf.
                    repeat(2) { i ->
                        InlineLabel("loop" + i, "Line " + i, Mod.tint(7))
                    }
                    // Static text with reactive modifier -> still fuses via InlineLabelLeaf.
                    InlineLabel("reactiveMod", "Static", Mod.tint(if (flag) 1 else 2))
                    // Dynamic text prop -> must NOT take static leaf fast path.
                    InlineLabel("dynText", dynamicProp, Mod.tint(3))
                    // Dynamic other prop (extra) -> must NOT take static leaf fast path.
                    InlineLabel("dynExtra", "Static", Mod.tint(4), extra = extraSig)
                    Button("flip") { flag = !flag; extraSig = 20 }
                }

                fun run(): List<String> {
                    val log = mutableListOf<String>()
                    val rec = Rec(log)
                    var prop by signal("hello")
                    root {
                        invokeUi({ Screen(prop) }, rec)
                    }
                    log += "--"
                    prop = "world"
                    rec.click("flip")
                    flush()
                    return log
                }
                """
                    .trimIndent(),
            )
        assertEquals(
            listOf(
                "loop0=Line 0",
                "loop0=#7",
                "loop1=Line 1",
                "loop1=#7",
                "reactiveMod=Static",
                "reactiveMod=#2",
                "dynText=hello",
                "dynText=#3",
                "dynExtra=Static",
                "dynExtra:e=10",
                "dynExtra=#4",
                "--",
                "reactiveMod=#1",
                "dynText=world",
                "dynExtra:e=20",
            ),
            result.call("AppKt", "run"),
        )
        // Verify PreludeKt.tint (which allocates TintMod) is NOT called for loop0/loop1/reactiveMod
        // (only for dynText and dynExtra); static leaves fuse to PreludeKt.fuseTint instead.
        val screenBytecode =
            javap(result, "AppKt")
                .substringAfter("void Screen(")
                .substringBefore("public static final")
        val tintFactoryCalls = Regex("PreludeKt\\.tint:").findAll(screenBytecode).count()
        assertEquals(
            2,
            tintFactoryCalls,
            "Only dynText and dynExtra should call PreludeKt.tint; static leaves must fuse:\n$screenBytecode",
        )
        assertTrue(
            "PreludeKt.fuseTint:" in screenBytecode,
            "Static leaves must inline fused appliers:\n$screenBytecode",
        )
    }
}
