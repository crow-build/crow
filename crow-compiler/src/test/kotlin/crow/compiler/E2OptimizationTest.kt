package crow.compiler

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private const val OPT_PRELUDE =
    """
import crow.runtime.*
import crow.signals.*

class Rec(val log: MutableList<String>) : UiScope {
    var openedRegions = 0
    var capturedIntProp: IntProp? = null
    val capturedProps = ArrayList<Prop<*>?>()
    val clicks = HashMap<String, () -> Unit>()
    override fun openRegion(): UiRegion {
        openedRegions++
        return object : UiRegion {
            override val scope: UiScope = this@Rec
            override fun clear() { log += "clear" }
        }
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
    rec.capturedProps += live
    if (live != null) bind(live, Sink(rec.log, id)) else rec.log += id + "=" + untrack { text }
}

@Ui fun IntReceiver(@Once id: String, value: Int) {
    val rec = currentUiScope() as Rec
    val live = liveIntProp(value)
    rec.capturedIntProp = live
    if (live != null) bindInt(live, Sink(rec.log, id)) else rec.log += id + "=static:" + untrack { value }
}

@Ui fun Button(@Once id: String, onClick: () -> Unit) {
    (currentUiScope() as Rec).clicks[id] = onClick
}
"""

/**
 * E2 code-size compiler optimizations: direct primitive-signal pass-through, 1-branch uiIf,
 * conditional-liveness static reads.
 */
class E2OptimizationTest {

    private fun compile(name: String, app: String) =
        TestCompiler.compile(name, mapOf("Prelude.kt" to OPT_PRELUDE, "App.kt" to app)).assertOk()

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
    fun intSignalPassesDirectlyAsIntPropWithoutSlotOrTable() {
        val result =
            compile(
                "directIntSignal",
                """
                import crow.runtime.*
                import crow.signals.*

                @Ui fun Screen(state: IntSignal) {
                    IntReceiver("a", state.intValue)
                    IntReceiver("b", state.intValue)
                }

                @OptIn(GeneratedCodeApi::class)
                fun run(): List<String> {
                    val log = ArrayList<String>()
                    val rec = Rec(log)
                    val state = intSignal(5)
                    root { dispose ->
                        invokeUi({ Screen(state) }, rec)
                        log += "same=" + (rec.capturedIntProp === state)
                        state.intValue = 9
                        flush()
                        dispose()
                    }
                    return log
                }
                """
                    .trimIndent(),
            )
        assertEquals(listOf("a=#5", "b=#5", "same=true", "a=#9", "b=#9"), run(result))
        val bytecode = javap(result, "AppKt")
        assertFalse(
            bytecode.contains("IntSlot"),
            "direct IntSignal pass-through must not allocate IntSlot:\n$bytecode",
        )
        assertFalse(
            bytecode.contains("IntTable"),
            "direct IntSignal pass-through must not create IntTable:\n$bytecode",
        )
    }

    @Test
    fun signalAndDerivedReadsPassDirectlyAsPropWithoutSlotOrTable() {
        val result =
            compile(
                "directRefSignal",
                """
                import crow.runtime.*
                import crow.signals.*

                @Ui fun Screen(title: Signal<String>, upper: Derived<String>) {
                    Label("a", title.value)
                    Label("b", upper.value)
                    Label("c", title())
                }

                @OptIn(GeneratedCodeApi::class)
                fun run(): List<String> {
                    val log = ArrayList<String>()
                    val rec = Rec(log)
                    val title = signal("Hi")
                    root { dispose ->
                        val upper = derived { title.value.uppercase() }
                        invokeUi({ Screen(title, upper) }, rec)
                        val props = rec.capturedProps
                        log += "same=" + (props[0] === title) + "," + (props[1] === upper) + "," +
                            (props[2] === title)
                        title.value = "Yo"
                        flush()
                        dispose()
                    }
                    return log
                }
                """
                    .trimIndent(),
            )
        assertEquals(
            listOf("a=Hi", "b=HI", "c=Hi", "same=true,true,true", "a=Yo", "b=YO", "c=Yo"),
            run(result),
        )
        val bytecode = javap(result, "AppKt")
        assertFalse(bytecode.contains("RefSlot"), "bare reads must not use RefSlot:\n$bytecode")
        assertFalse(bytecode.contains("RefTable"), "bare reads must not use RefTable:\n$bytecode")
    }

    @Test
    fun otherReadImplementationsGetAGetterThatReadsValue() {
        val result =
            compile(
                "directRefCustomRead",
                """
                import crow.runtime.*
                import crow.signals.*

                class Shout(private val source: Signal<String>) : Read<String> {
                    override val value: String get() = source.value + "!"
                    override fun peek(): String = source.peek() + "!"
                }

                @Ui fun Screen(shout: Shout) {
                    Label("a", shout.value)
                }

                @OptIn(GeneratedCodeApi::class)
                fun run(): List<String> {
                    val log = ArrayList<String>()
                    val rec = Rec(log)
                    val source = signal("hey")
                    val shout = Shout(source)
                    root { dispose ->
                        invokeUi({ Screen(shout) }, rec)
                        log += "wrapped=" + (rec.capturedProps[0] !== (shout as Any))
                        source.value = "ho"
                        flush()
                        dispose()
                    }
                    return log
                }
                """
                    .trimIndent(),
            )
        assertEquals(listOf("a=hey!", "wrapped=true", "a=ho!"), run(result))
        val bytecode = javap(result, "AppKt")
        assertTrue(bytecode.contains("propOf"), "a stable Read uses propOf:\n$bytecode")
        assertFalse(bytecode.contains("RefSlot"), "no RefSlot for a stable Read:\n$bytecode")
    }

    @Test
    fun readsThroughAnOpenPropertyOrAnInvokeOverrideKeepTheGeneralPath() {
        val result =
            compile(
                "directRefNegative",
                """
                import crow.runtime.*
                import crow.signals.*

                open class Holder(open val title: Signal<String>)

                class Loud(private val source: Signal<String>) : Read<String> {
                    override val value: String get() = source.value
                    override fun peek(): String = source.peek()
                    override fun invoke(): String = source.value.uppercase()
                }

                @Ui fun Screen(holder: Holder, loud: Loud) {
                    Label("a", holder.title.value)
                    Label("b", loud())
                }

                @OptIn(GeneratedCodeApi::class)
                fun run(): List<String> {
                    val log = ArrayList<String>()
                    val rec = Rec(log)
                    val title = signal("x")
                    root { dispose ->
                        invokeUi({ Screen(Holder(title), Loud(title)) }, rec)
                        title.value = "y"
                        flush()
                        dispose()
                    }
                    return log
                }
                """
                    .trimIndent(),
            )
        assertEquals(listOf("a=x", "b=X", "a=y", "b=Y"), run(result))
        val bytecode = javap(result, "AppKt")
        assertFalse(bytecode.contains("propOf"), "these reads must skip propOf:\n$bytecode")
        assertTrue(bytecode.contains("RefSlot"), "they keep the thunk-table path:\n$bytecode")
    }

    @Test
    fun singleBranchIfOnForwardedBooleanPropUsesUiIfAndOpensZeroRegionsWhenStatic() {
        val result =
            compile(
                "singleBranchForwarded",
                """
                import crow.runtime.*
                import crow.signals.*

                @Ui fun ShowIf(flag: Boolean) {
                    if (flag) Label("x", "shown")
                }

                @OptIn(GeneratedCodeApi::class)
                fun run(): List<String> {
                    val log = ArrayList<String>()
                    root { dispose ->
                        val staticTrue = Rec(log)
                        invokeUi({ ShowIf(true) }, staticTrue)
                        log += "staticTrueRegions=" + staticTrue.openedRegions

                        val staticFalse = Rec(log)
                        invokeUi({ ShowIf(false) }, staticFalse)
                        log += "staticFalseRegions=" + staticFalse.openedRegions

                        val live = Rec(log)
                        val b = booleanSignal(false)
                        invokeUi({ ShowIf(b.booleanValue) }, live)
                        log += "liveRegions=" + live.openedRegions
                        b.booleanValue = true
                        flush()
                        b.booleanValue = false
                        flush()
                        dispose()
                    }
                    return log
                }
                """
                    .trimIndent(),
            )
        assertEquals(
            listOf(
                "x=shown",
                "staticTrueRegions=0",
                "staticFalseRegions=0",
                "clear",
                "liveRegions=1",
                "clear",
                "x=shown",
                "clear",
            ),
            run(result),
        )
        val bytecode = javap(result, "AppKt")
        assertTrue(bytecode.contains("uiIf"), "1-branch if must lower to uiIf:\n$bytecode")
        assertFalse(
            bytecode.contains("uiSwitch"),
            "1-branch if must not lower to uiSwitch:\n$bytecode",
        )
    }

    @Test
    fun singleBranchIfOnDirectBooleanSignalAvoidsSelectorLambda() {
        val result =
            compile(
                "singleBranchBooleanSignal",
                """
                import crow.runtime.*
                import crow.signals.*

                @Ui fun Screen(flag: BooleanSignal) {
                    if (flag.booleanValue) Label("d", "yes")
                }

                @OptIn(GeneratedCodeApi::class)
                fun run(): List<String> {
                    val log = ArrayList<String>()
                    val rec = Rec(log)
                    val flag = booleanSignal(true)
                    root { dispose ->
                        invokeUi({ Screen(flag) }, rec)
                        flag.booleanValue = false
                        flush()
                        flag.booleanValue = true
                        flush()
                        dispose()
                    }
                    return log
                }
                """
                    .trimIndent(),
            )
        assertEquals(listOf("clear", "d=yes", "clear", "clear", "d=yes"), run(result))
        val bytecode = javap(result, "AppKt")
        assertTrue(
            bytecode.contains("uiIf"),
            "direct BooleanSignal if must lower to uiIf:\n$bytecode",
        )
        assertFalse(
            bytecode.contains("uiSwitch"),
            "direct BooleanSignal if must not lower to uiSwitch:\n$bytecode",
        )
    }

    @Test
    fun conditionalLivenessStaticPathReadsRawWithoutReadProp() {
        val result =
            compile(
                "condLiveStatic",
                """
                import crow.runtime.*
                import crow.signals.*

                @Ui fun Sum(a: Int, b: Int) {
                    Label("s", "sum=" + (a + b))
                }

                @OptIn(GeneratedCodeApi::class)
                fun run(): List<String> {
                    val log = ArrayList<String>()
                    val rec = Rec(log)
                    val x = intSignal(10)
                    root { dispose ->
                        invokeUi({ Sum(2, 3) }, rec)
                        invokeUi({ Sum(x.intValue, 4) }, rec)
                        x.intValue = 20
                        flush()
                        dispose()
                    }
                    return log
                }
                """
                    .trimIndent(),
            )
        assertEquals(listOf("s=sum=5", "s=sum=14", "s=sum=24"), run(result))
        // In Sum's body itself (not its getter lambda), the static branch must not call
        // readIntProp.
        val bytecode = javap(result, "AppKt")
        val sumMethod =
            bytecode
                .substringAfter("public static final void Sum(")
                .substringBefore("public static final")
        assertFalse(
            sumMethod.contains("readIntProp"),
            "static branch of conditionallyLive must read raw params directly without readIntProp:\n$sumMethod",
        )
    }

    @Test
    fun localIntSignalLowersIntoLocalGraph() {
        val result =
            compile(
                "localIntSignal",
                """
                import crow.runtime.*
                import crow.signals.*

                @Ui fun Counter() {
                    var n by intSignal(0)
                    Button("inc") { n++ }
                    IntReceiver("n", n)
                }

                @OptIn(GeneratedCodeApi::class)
                fun run(): List<String> {
                    val log = ArrayList<String>()
                    val rec = Rec(log)
                    root { dispose ->
                        invokeUi({ Counter() }, rec)
                        log += "fused=" + (rec.capturedIntProp is LocalIntSlot)
                        rec.click("inc")
                        flush()
                        dispose()
                    }
                    return log
                }
                """
                    .trimIndent(),
            )
        assertEquals(listOf("n=#0", "fused=true", "n=#1"), run(result))
    }

    @Test
    fun openValSignalPropertyIsNotHoistedAsStableDirectProp() {
        val result =
            compile(
                "openValSignalProp",
                """
                import crow.runtime.*
                import crow.signals.*

                open class Holder(open val count: IntSignal)

                class SwitchingHolder(
                    val a: IntSignal,
                    val b: IntSignal,
                    val useB: BooleanSignal,
                ) : Holder(a) {
                    override val count: IntSignal
                        get() = if (useB.booleanValue) b else a
                }

                @Ui fun Screen(holder: Holder) {
                    IntReceiver("h", holder.count.intValue)
                }

                @OptIn(GeneratedCodeApi::class)
                fun run(): List<String> {
                    val log = ArrayList<String>()
                    val rec = Rec(log)
                    val a = intSignal(1)
                    val b = intSignal(20)
                    val useB = booleanSignal(false)
                    val holder: Holder = SwitchingHolder(a, b, useB)
                    root { dispose ->
                        invokeUi({ Screen(holder) }, rec)
                        useB.booleanValue = true
                        flush()
                        b.intValue = 25
                        flush()
                        dispose()
                    }
                    return log
                }
                """
                    .trimIndent(),
            )
        assertEquals(listOf("h=#1", "h=#20", "h=#25"), run(result))
    }

    @Test
    fun customIntPropWithUnrelatedValuePropertyIsNotBypassed() {
        val result =
            compile(
                "customIntProp",
                """
                import crow.runtime.*
                import crow.signals.*

                class CustomProp(private val backing: IntSignal) : IntProp {
                    override fun get(): Int = 999
                    val intValue: Int get() = backing.intValue
                }

                @Ui fun Screen(prop: CustomProp) {
                    IntReceiver("c", prop.intValue)
                }

                @OptIn(GeneratedCodeApi::class)
                fun run(): List<String> {
                    val log = ArrayList<String>()
                    val rec = Rec(log)
                    val backing = intSignal(7)
                    val prop = CustomProp(backing)
                    root { dispose ->
                        invokeUi({ Screen(prop) }, rec)
                        backing.intValue = 8
                        flush()
                        dispose()
                    }
                    return log
                }
                """
                    .trimIndent(),
            )
        assertEquals(listOf("c=#7", "c=#8"), run(result))
    }
}
