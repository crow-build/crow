package crow.compiler

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A miniature of Crow UI's modifier contract: every applier logs what it writes. */
private const val PRELUDE =
    """
import crow.runtime.*
import crow.signals.*

class Rec(val log: MutableList<String>) : UiScope
class Env
class Node(val log: MutableList<String>) : IntBindable {
    override fun applyInt(slot: Int, value: Int) {
        log += if (slot == 1) "borderColor=" + value else "color=" + value
    }
}

var lastClick: (() -> Unit)? = null
var lastSizeChanged: ((Int, Int) -> Unit)? = null

@JvmInline value class Dp(val value: Int)

@Props
open class Mod internal constructor(val outer: Mod?) {
    companion object : Mod(null)
    open fun applySelf(n: Node, env: Env) {}
    fun applyTo(n: Node, env: Env) { outer?.applyTo(n, env); applySelf(n, env) }
}
class PadMod(outer: Mod, val v: Int) : Mod(outer) { override fun applySelf(n: Node, env: Env) = fusePad(n, env, v) }
class TintMod(outer: Mod, val color: Int, val live: IntProp?) : Mod(outer) {
    override fun applySelf(n: Node, env: Env) = tintWith(n, color, live)
}
class ClickMod(outer: Mod, val h: () -> Unit) : Mod(outer) { override fun applySelf(n: Node, env: Env) = fuseClick(n, env, h) }
class ClipMod(outer: Mod, val shape: String) : Mod(outer) { override fun applySelf(n: Node, env: Env) = fuseClip(n, env, shape) }
class BorderMod(outer: Mod, val width: Int, val color: Int, val live: IntProp?, val shape: String) : Mod(outer) {
    override fun applySelf(n: Node, env: Env) = borderWith(n, width, color, live, shape)
}
class SizeChangedMod(outer: Mod, val cb: (Int, Int) -> Unit) : Mod(outer) {
    override fun applySelf(n: Node, env: Env) = fuseOnSizeChanged(n, env, cb)
}
class CustomMod(outer: Mod, val tag: String) : Mod(outer) { override fun applySelf(n: Node, env: Env) { n.log += "custom " + tag } }

@IntrinsicModifier("fusePad") fun Mod.pad(v: Int): Mod = PadMod(this, v)
@Props @IntrinsicModifier("fuseTint") fun Mod.tint(color: Int): Mod = TintMod(this, color, liveIntProp(color))
@IntrinsicModifier("fuseClick") fun Mod.click(h: () -> Unit): Mod = ClickMod(this, h)
@IntrinsicModifier("fuseClip") fun Mod.clip(shape: String): Mod = ClipMod(this, shape)
@Props @IntrinsicModifier("fuseBorder") fun Mod.border(@Once width: Dp, color: Int, @Once shape: String = "rect"): Mod =
    BorderMod(this, width.value, color, liveIntProp(color), shape)
@IntrinsicModifier("fuseOnSizeChanged") fun Mod.onSizeChanged(cb: (Int, Int) -> Unit): Mod = SizeChangedMod(this, cb)
fun Mod.custom(tag: String): Mod = CustomMod(this, tag)

fun fusePad(n: Node, env: Env, v: Int) { n.log += "pad " + v }
@Props fun fuseTint(@Once n: Node, @Once env: Env, color: Int) = tintWith(n, color, liveIntProp(color))
fun fuseClick(n: Node, env: Env, h: () -> Unit) { lastClick = h; n.log += "click" }
fun fuseClip(n: Node, env: Env, shape: String) { n.log += "clip " + shape }
@Props fun fuseBorder(@Once n: Node, @Once env: Env, @Once width: Dp, @BoundTo(1) color: Int, @Once shape: String = "rect") =
    borderWith(n, width.value, color, liveIntProp(color), shape)
fun fuseOnSizeChanged(n: Node, env: Env, cb: (Int, Int) -> Unit) { lastSizeChanged = cb; n.log += "onSizeChanged" }
fun tintWith(n: Node, color: Int, live: IntProp?) { if (live != null) bindInt(live, n) else n.log += "tint " + color }
fun borderWith(n: Node, width: Int, color: Int, live: IntProp?, shape: String) {
    n.log += "border " + width + " " + shape + " " + (if (live != null) untrackOr(0) { live.get() } else color)
    if (live != null) bindInt(live, n, 1)
}

val NotFused: (Node, Env) -> Unit = { _, _ -> }

@Ui @FusedTarget("BoxFused")
inline fun Box(mod: Mod = Mod, content: @Ui () -> Unit = {}) { BoxFused(mod, NotFused, content) }

@Ui
inline fun BoxFused(mod: Mod = Mod, @FusedModifiers fused: (Node, Env) -> Unit, content: @Ui () -> Unit = {}) {
    val rec = currentUiScope() as Rec
    val n = Node(rec.log)
    rec.log += "box"
    mod.applyTo(n, Env())
    fused(n, Env())
    invokeUi(content, rec)
}
"""

/**
 * RFC §6.4: built-in modifier chains at inline container calls are written straight into the node.
 */
class ModifierFusionTest {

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
    fun fusedChainsApplyExactlyLikeTheSameChainBuiltAtRuntime() {
        val result =
            compile(
                "fusion-equivalence",
                """
                import crow.runtime.*
                import crow.signals.*

                @Ui fun Fused(opaque: Mod) {
                    Box(Mod.pad(1).tint(2).pad(3))
                    Box(opaque.pad(4))
                    Box(Mod.pad(5).custom("x").pad(6))
                    Box(Mod.pad(7).custom("y"))
                }

                @Ui fun Unfused(opaque: Mod) {
                    val a = Mod.pad(1).tint(2).pad(3)
                    val b = opaque.pad(4)
                    val c = Mod.pad(5).custom("x").pad(6)
                    val d = Mod.pad(7).custom("y")
                    Box(a); Box(b); Box(c); Box(d)
                }

                fun runFused(): List<String> {
                    val log = mutableListOf<String>()
                    val opaque = Mod.custom("o")
                    root { invokeUi({ Fused(opaque) }, Rec(log)) }
                    return log
                }

                fun runUnfused(): List<String> {
                    val log = mutableListOf<String>()
                    val opaque = Mod.custom("o")
                    root { invokeUi({ Unfused(opaque) }, Rec(log)) }
                    return log
                }
                """
                    .trimIndent(),
            )
        val expected =
            listOf(
                "box",
                "pad 1",
                "tint 2",
                "pad 3",
                "box",
                "custom o",
                "pad 4",
                "box",
                "pad 5",
                "custom x",
                "pad 6",
                "box",
                "pad 7",
                "custom y",
            )
        assertEquals(expected, result.call("AppKt", "runFused"))
        assertEquals(expected, result.call("AppKt", "runUnfused"))
        val fused =
            javap(result, "AppKt")
                .substringAfter("void Fused(")
                .substringBefore("public static final")
        // Factories build modifier objects. Chains 1 and 2 are fully fused (no factory calls);
        // chains 3
        // and 4 keep the pad that precedes a custom modifier: one pad call each, and no tint call.
        assertEquals(2, Regex("PreludeKt\\.pad:").findAll(fused).count(), fused)
        assertFalse("PreludeKt.tint:" in fused, fused)
    }

    @Test
    fun argumentsAreEvaluatedInSourceOrder() {
        val result =
            compile(
                "fusion-order",
                """
                import crow.runtime.*
                import crow.signals.*

                var i = 0
                fun next(log: MutableList<String>): Int { log += "arg " + i; return i++ }

                @Ui fun App() {
                    val log = (currentUiScope() as Rec).log
                    Box(Mod.pad(next(log)).pad(next(log))) { log += "content" }
                }

                fun run(): List<String> {
                    val log = mutableListOf<String>()
                    root { invokeUi({ App() }, Rec(log)) }
                    return log
                }
                """
                    .trimIndent(),
            )
        assertEquals(
            listOf("arg 0", "arg 1", "box", "pad 0", "pad 1", "content"),
            result.call("AppKt", "run"),
        )
    }

    @Test
    fun reactiveArgumentsAndLocalStateWorkThroughFusedAppliers() {
        val result =
            compile(
                "fusion-reactive",
                """
                import crow.runtime.*
                import crow.signals.*

                @Ui fun Liked() {
                    var liked by signal(false)
                    Box(Mod.click { liked = !liked }.tint(if (liked) 1 else 2))
                }

                fun run(): List<String> {
                    val log = mutableListOf<String>()
                    root { invokeUi({ Liked() }, Rec(log)) }
                    log += "--"
                    lastClick!!()
                    flush()
                    return log
                }
                """
                    .trimIndent(),
            )
        assertEquals(
            listOf("box", "click", "color=2", "--", "color=1"),
            result.call("AppKt", "run"),
        )
        val liked =
            javap(result, "AppKt")
                .substringAfter("void Liked(")
                .substringBefore("public static final")
        assertTrue("LocalIntSlot" in liked, "the reactive argument is a fused local slot\n$liked")
        assertFalse(
            "PreludeKt.tint:" in liked || "PreludeKt.click:" in liked,
            "no modifier factories\n$liked",
        )
    }

    @Test
    fun aFactoryWhoseApplierDoesNotMatchIsACompileError() {
        val result =
            TestCompiler.compile(
                "fusion-contract",
                mapOf(
                    "Bad.kt" to
                        """
                        import crow.runtime.*

                        @Props open class M internal constructor(val outer: M?) { companion object : M(null) }
                        class Node
                        class Env

                        @IntrinsicModifier("fuseWide") fun M.wide(v: Int): M = this
                        fun fuseWide(n: Node, env: Env, v: Long) {} // Long, not Int
                        """
                            .trimIndent()
                ),
            )
        assertFalse(result.ok, "a mismatched applier must not compile")
        assertTrue(
            "@IntrinsicModifier on wide names no applier of the right shape" in result.messages,
            result.messages,
        )
    }

    @Test
    fun clipFusesAtItsPlaceInTheChain() {
        val result =
            compile(
                "fusion-clip",
                """
                import crow.runtime.*
                import crow.signals.*

                @Ui fun Clipped() {
                    Box(Mod.pad(4).clip("rounded-12").tint(9).pad(8))
                }

                @Ui fun UnfusedClipped() {
                    val m = Mod.pad(4).clip("rounded-12").tint(9).pad(8)
                    Box(m)
                }

                fun runFused(): List<String> {
                    val log = mutableListOf<String>()
                    root { invokeUi({ Clipped() }, Rec(log)) }
                    return log
                }

                fun runUnfused(): List<String> {
                    val log = mutableListOf<String>()
                    root { invokeUi({ UnfusedClipped() }, Rec(log)) }
                    return log
                }
                """
                    .trimIndent(),
            )
        val expected = listOf("box", "pad 4", "clip rounded-12", "tint 9", "pad 8")
        assertEquals(expected, result.call("AppKt", "runFused"))
        assertEquals(expected, result.call("AppKt", "runUnfused"))
        val code =
            javap(result, "AppKt")
                .substringAfter("void Clipped(")
                .substringBefore("public static final")
        assertFalse("PreludeKt.clip:" in code, "clip factory must be fused away\n$code")
        assertTrue("PreludeKt.fuseClip:" in code, "fuseClip applier must be called directly\n$code")
    }

    @Test
    fun borderFusesStaticAndLiveColorWithDefaultAndCustomShape() {
        val result =
            compile(
                "fusion-border",
                """
                import crow.runtime.*
                import crow.signals.*

                @Ui fun Bordered() {
                    var active by signal(false)
                    Box(
                        Mod
                            .click { active = !active }
                            .border(Dp(2), if (active) 10 else 20)
                            .border(Dp(4), 30, "circle")
                    )
                }

                fun run(): List<String> {
                    val log = mutableListOf<String>()
                    root { invokeUi({ Bordered() }, Rec(log)) }
                    log += "--"
                    lastClick!!()
                    flush()
                    return log
                }
                """
                    .trimIndent(),
            )
        assertEquals(
            listOf(
                "box",
                "click",
                "border 2 rect 20",
                "border 4 circle 30",
                "--",
                "borderColor=10",
            ),
            result.call("AppKt", "run"),
        )
        val code =
            javap(result, "AppKt")
                .substringAfter("void Bordered(")
                .substringBefore("public static final")
        assertFalse("\"border-" in code, "border factory must be fused away\n$code")
        assertTrue("\"fuseBorder-" in code, "fuseBorder applier must be called directly\n$code")
    }

    @Test
    fun onSizeChangedFusesCallbackAndUpdatesLocalState() {
        val result =
            compile(
                "fusion-size-changed",
                """
                import crow.runtime.*
                import crow.signals.*

                @Ui fun Measured() {
                    var width by signal(0)
                    var height by signal(0)
                    Box(Mod.pad(2).onSizeChanged { w, h -> width = w; height = h }.tint(width * 100 + height))
                }

                fun run(): List<String> {
                    val log = mutableListOf<String>()
                    root { invokeUi({ Measured() }, Rec(log)) }
                    log += "--"
                    lastSizeChanged!!(32, 18)
                    flush()
                    return log
                }
                """
                    .trimIndent(),
            )
        assertEquals(
            listOf("box", "pad 2", "onSizeChanged", "color=0", "--", "color=3218"),
            result.call("AppKt", "run"),
        )
        val code =
            javap(result, "AppKt")
                .substringAfter("void Measured(")
                .substringBefore("public static final")
        assertFalse(
            "PreludeKt.onSizeChanged:" in code,
            "onSizeChanged factory must be fused away\n$code",
        )
        assertTrue(
            "PreludeKt.fuseOnSizeChanged:" in code,
            "fuseOnSizeChanged applier must be called directly\n$code",
        )
    }
}
