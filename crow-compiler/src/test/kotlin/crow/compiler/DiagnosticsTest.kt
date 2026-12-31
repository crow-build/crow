package crow.compiler

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DiagnosticsTest {

    private val prelude =
        """
        import crow.runtime.*
        import crow.signals.*

        @Ui fun Leaf(text: String) {}
        """
            .trimIndent()

    private fun diagnostics(code: String): List<String> {
        val result = TestCompiler.compile("diag", mapOf("Prelude.kt" to prelude, "App.kt" to code))
        return Regex("""\[(CR\d{4})]""").findAll(result.messages).map { it.groupValues[1] }.toList()
    }

    @Test
    fun frozenReactiveReadsInValsAreErrors() {
        val found =
            diagnostics(
                """
                import crow.runtime.*
                import crow.signals.*

                @Ui fun A(name: String, items: Signal<List<Int>>) {
                    var count by signal(0)
                    val doubled = count * 2                                  // signal-delegated local
                    val greeting = "Hi " + name                              // prop
                    val total = listOf(1, 2).sumOf { it * items.value.size } // through an inline lambda
                    Leaf(greeting + doubled + total)
                }
                """
                    .trimIndent()
            )
        assertEquals(listOf("CR1001", "CR1001", "CR1001"), found)
    }

    @Test
    fun readsOfAnythingReadableFreezeToo() {
        // Resource (and Animatable, a query's resource) implement Read; the check walks supertypes.
        val found =
            diagnostics(
                """
                import crow.runtime.*
                import crow.signals.*

                class Gauge : Read<Int> {
                    override val value: Int get() = 0
                    override fun peek(): Int = 0
                }

                @Ui fun C(gauge: Gauge) {
                    val r = resource { 1 }
                    val loaded = r.value      // a Resource
                    val level = gauge.value   // an app's own Read
                    Leaf("${'$'}loaded ${'$'}level")
                }
                """
                    .trimIndent()
            )
        assertEquals(listOf("CR1001", "CR1001"), found)
    }

    @Test
    fun explicitFormsAndUiArgumentsAreFine() {
        val found =
            diagnostics(
                """
                import crow.runtime.*
                import crow.signals.*

                @Ui fun B(name: String, @Once seed: Int) {
                    var count by signal(seed)
                    val doubled by { count * 2 }          // derived: stays current
                    val first = untrack { count }         // deliberate one-time read
                    val start = seed                      // @Once: read once by design
                    val handler = { count++ }             // handlers may read and write
                    Leaf("${'$'}name ${'$'}count ${'$'}doubled ${'$'}first ${'$'}start") // UI arguments become getters
                    if (count > 3) Leaf("many")           // conditions become tracked selectors
                    handler()
                }

                fun notUi(s: Signal<Int>): Int {
                    val v = s.value                       // ordinary code: plain reads
                    s.value = v + 1
                    return v
                }
                """
                    .trimIndent()
            )
        assertEquals(emptyList(), found)
    }

    @Test
    fun writesWhileBuildingUiAreErrors() {
        val result =
            TestCompiler.compile(
                "diag-writes",
                mapOf(
                    "Prelude.kt" to prelude,
                    "App.kt" to
                        """
                        import crow.runtime.*
                        import crow.signals.*

                        @Ui fun C(external: Signal<Int>) {
                            var count by signal(0)
                            count = 5
                            external.value = 1
                            val onClick = { count++ }
                            Leaf("x")
                        }
                        """
                            .trimIndent(),
                ),
            )
        val found =
            Regex("""\[(CR\d{4})]""").findAll(result.messages).map { it.groupValues[1] }.toList()
        assertEquals(listOf("CR1002", "CR1002"), found, result.messages)
        assertTrue(
            "'count' is written while the component is building its UI" in result.messages,
            result.messages,
        )
    }

    @Test
    fun uiLambdaStoredInPropertyOrConstructorParamIsAnError() {
        val result =
            TestCompiler.compile(
                "diag-ui-field",
                mapOf(
                    "Prelude.kt" to prelude,
                    "App.kt" to
                        """
                        import crow.runtime.*

                        class Holder(
                            val slot: @Ui () -> Unit,
                            rawSlot: @Ui () -> Unit,
                            val normalCallback: () -> Unit,
                        ) {
                            var mutableSlot: (@Ui () -> Unit)? = null
                        }

                        @Ui fun ValidParam(content: @Ui () -> Unit) {
                            content()
                        }
                        """
                            .trimIndent(),
                ),
            )
        val found =
            Regex("""\[(CR\d{4})]""").findAll(result.messages).map { it.groupValues[1] }.toList()
        assertEquals(listOf("CR1003", "CR1003", "CR1003"), found, result.messages)
    }

    @Test
    fun reactiveReadsInValsAndWritesInsideUiLambdasAreErrors() {
        val found =
            diagnostics(
                """
                import crow.runtime.*
                import crow.signals.*

                @Props class BoxModifier {
                    @Props fun label(text: String): BoxModifier = this
                }
                @Ui fun Container(
                    leading: (@Ui () -> Unit)? = null,
                    content: @Ui () -> Unit,
                ) {
                    leading?.invoke()
                    content()
                }
                @Ui fun Action(onClick: () -> Unit, content: @Ui () -> Unit) { content() }

                @Ui fun Screen(title: String) {
                    var count by signal(0)
                    val doubled = derived { count * 2 }
                    Container(
                        leading = {
                            val header = title             // CR1001 inside nullable named @Ui lambda
                            val mod = BoxModifier().label(if (count > 0) "pos" else "zero") // @Props: allowed
                            Leaf("${'$'}header ${'$'}mod")
                        },
                    ) {
                        val snap = doubled.value           // CR1001 inside trailing @Ui lambda
                        val frozenProp = title             // CR1001 prop snapshot inside @Ui lambda
                        count = 1                          // CR1002 write inside @Ui lambda
                        Action(onClick = {
                            val ok = doubled.value         // non-@Ui click handler: allowed
                            count = ok + 1                 // non-@Ui click handler: allowed
                        }) {
                            val inner = count              // CR1001 inside nested @Ui lambda
                            val explicit = untrack { doubled.value } // untrack: allowed
                            Leaf("${'$'}snap ${'$'}frozenProp ${'$'}inner ${'$'}explicit")
                        }
                    }
                }
                """
                    .trimIndent()
            )
        assertEquals(listOf("CR1001", "CR1001", "CR1001", "CR1002", "CR1001"), found)
    }

    @Test
    fun cr1003CatchesUiLambdaInFieldsConstructorsAndTypealiases() {
        val found =
            diagnostics(
                """
                package t
                import crow.runtime.Ui

                typealias UiBlock = @Ui () -> Unit

                class Holder(
                    val direct: @Ui () -> Unit,
                    val aliased: UiBlock,
                ) {
                    val fieldDirect: (@Ui () -> Unit)? = null
                    val fieldAliased: Pair<String, UiBlock>? = null
                }
                """
                    .trimIndent()
            )
        assertEquals(listOf("CR1003", "CR1003", "CR1003", "CR1003"), found)
    }

    @Test
    fun cr1001AndCr1002CatchPrimitiveSignalValueProperties() {
        val found =
            diagnostics(
                """
                package t
                import crow.runtime.Ui
                import crow.signals.intSignal

                @Ui fun Screen() {
                    val count = intSignal(0)
                    val snap = count.intValue
                    count.intValue = snap + 1
                }
                """
                    .trimIndent()
            )
        assertEquals(listOf("CR1001", "CR1002"), found)
    }

    @Test
    fun cr1001AndCr1002ApplyInsideLocalUiLambdas() {
        val result =
            TestCompiler.compile(
                "diag-local-ui",
                mapOf(
                    "Prelude.kt" to prelude,
                    "App.kt" to
                        """
                        import crow.runtime.*
                        import crow.signals.*

                        @Ui fun Screen(title: String, @Once flag: Boolean) {
                            var count by signal(0)
                            val ok: @Ui () -> Unit = {
                                Leaf("${'$'}title ${'$'}count")
                            }
                            val badVal: @Ui () -> Unit = {
                                val snap = count
                                count = 1
                                Leaf("${'$'}snap")
                            }
                            val badBranch: @Ui () -> Unit = if (flag) {
                                {
                                    val snap2 = title
                                    count = 2
                                    Leaf(snap2)
                                }
                            } else {
                                { Leaf("else") }
                            }
                            var badVar: @Ui () -> Unit = { Leaf("init") }
                            badVar = {
                                val snap3 = count
                                count = 3
                                Leaf("${'$'}snap3")
                            }
                            ok()
                            badVal()
                            badBranch()
                            badVar()
                        }
                        """
                            .trimIndent(),
                ),
            )
        val found =
            Regex("""\[(CR\d{4})]""").findAll(result.messages).map { it.groupValues[1] }.toList()
        assertEquals(
            listOf("CR1001", "CR1002", "CR1001", "CR1002", "CR1001", "CR1002"),
            found,
            result.messages,
        )
    }

    private val oncePrelude =
        """
        import crow.runtime.*
        import crow.signals.*

        class FakeStyle
        val StyleA = FakeStyle()
        val StyleB = FakeStyle()

        class FakeStyleBuilder {
            fun background(block: () -> Int) {}
        }
        fun fakeStyle(block: FakeStyleBuilder.() -> Unit): FakeStyle = FakeStyle()

        @Props
        open class FakeModifier {
            companion object : FakeModifier()
        }
        fun FakeModifier.padding(dp: Int): FakeModifier = this
        fun FakeModifier.style(s: FakeStyle): FakeModifier = this
        @Props fun FakeModifier.background(color: Int): FakeModifier = this
        @Props fun FakeModifier.border(@Once width: Int, color: Int): FakeModifier = this

        @Ui fun FakeBox(modifier: FakeModifier = FakeModifier, content: @Ui () -> Unit = {}) {}
        @Ui fun FakeButton(@Once onClick: () -> Unit, @Once style: FakeStyle = StyleA) {}
        @Ui fun FakeTextField(value: Signal<String>) {}
        @Ui fun Leaf(text: String) {}
        @Ui fun Measured(level: Int): Int = level
        """
            .trimIndent()

    private fun onceCompile(code: String) =
        TestCompiler.compile("diag-cr1005", mapOf("Prelude.kt" to oncePrelude, "App.kt" to code))

    @Test
    fun cr1005FlagsReactiveReadsInOnceAndPropsCarrierArguments() {
        val result =
            onceCompile(
                """
                import crow.runtime.*
                import crow.signals.*

                @Ui fun Screen(outerProp: FakeStyle) {
                    var active by signal(false)
                    val derivedStyle by { if (active) StyleA else StyleB }

                    // 1. Conditional @Once style
                    FakeButton(onClick = {}, style = if (active) StyleA else StyleB)
                    // 2. Conditional @Props-carrier Modifier
                    FakeBox(if (active) FakeModifier.padding(4) else FakeModifier.padding(8))
                    // 3. Non-@Props Modifier.style inside @Props-carrier Modifier
                    FakeBox(FakeModifier.style(if (active) StyleA else StyleB))
                    // 4. @Props Modifier.border: @Once width MUST flag; live color MUST NOT flag
                    FakeBox(FakeModifier.border(width = if (active) 2 else 1, color = if (active) 1 else 2))
                    // 5. Derived passed directly to @Once style
                    FakeButton(onClick = {}, style = derivedStyle)
                    // 6. Reactive receiver of a @Props extension call inside Modifier
                    FakeBox((if (active) FakeModifier.padding(4) else FakeModifier).background(1))
                    // 7. Outer live prop forwarded to child @Once param
                    FakeButton(onClick = {}, style = outerProp)
                }
                """
                    .trimIndent()
            )
        val found =
            Regex("""\[(CR\d{4})]""").findAll(result.messages).map { it.groupValues[1] }.toList()
        assertEquals(
            listOf("CR1005", "CR1005", "CR1005", "CR1005", "CR1005", "CR1005", "CR1005"),
            found,
            result.messages,
        )
        assertTrue("'style' is @Once" in result.messages, result.messages)
        assertTrue("'modifier' is @Once" in result.messages, result.messages)
        assertTrue("'width' is @Once" in result.messages, result.messages)
        assertTrue("'derivedStyle' is reactive" in result.messages, result.messages)
        assertTrue("'outerProp' is reactive" in result.messages, result.messages)
    }

    /** A function is never a prop, so one picked by a reactive read would stay what it was at mount. */
    @Test
    fun cr1005RejectsReactiveChoiceOfAFunctionArgument() {
        val result =
            onceCompile(
                """
                import crow.runtime.*
                import crow.signals.*

                @Ui fun Actions(onEdit: (() -> Unit)?, extra: (@Ui () -> Unit)? = null) { onEdit?.invoke(); extra?.invoke() }
                inline fun now(block: () -> Unit) { block() }

                class Row(val onEdit: () -> Unit)

                @Ui fun FrozenHandlers(row: Row) {
                    val ready = signal(false)
                    Actions(onEdit = if (ready.value) { { println("edit") } } else null)
                    Actions(onEdit = row.onEdit)
                    Actions(onEdit = null, extra = if (ready.value) { { Leaf("x") } } else null)
                }

                @Ui fun LiveHandlers(row: Row, @Once fixed: Row, @Once maybe: (() -> Unit)?) {
                    val ready = signal(false)
                    Actions(onEdit = { if (ready.value) println("edit") })
                    Actions(onEdit = { row.onEdit() })
                    Actions(onEdit = fixed.onEdit)
                    Actions(onEdit = if (maybe != null) { { maybe() } } else null)
                    Actions(onEdit = untrack { row.onEdit })
                    now { Leaf(if (ready.value) "a" else "b") }
                }
                """
                    .trimIndent()
            )
        assertEquals(
            listOf("CR1005", "CR1005", "CR1005"),
            Regex("""\[(CR\d{4})]""").findAll(result.messages).map { it.groupValues[1] }.toList(),
            result.messages,
        )
        assertTrue("'onEdit' is a function" in result.messages, result.messages)
        assertTrue("'extra' is a function" in result.messages, result.messages)
    }

    @Test
    fun cr1005AllowsLivePropsNonInlineLambdasUntrackBranchingAndSignalObjects() {
        val result =
            onceCompile(
                """
                import crow.runtime.*
                import crow.signals.*

                @Ui fun CleanScreen() {
                    var active by signal(false)
                    val textSignal = signal("hi")

                    // Live @Props argument
                    FakeBox(FakeModifier.background(if (active) 1 else 2))
                    // Non-inline style { } builder lambda
                    FakeButton(onClick = {}, style = fakeStyle { background { if (active) 1 else 2 } })
                    // Explicit untrack { }
                    FakeButton(onClick = {}, style = untrack { if (active) StyleA else StyleB })
                    // Branching outside the component
                    if (active) FakeButton(onClick = {}, style = StyleA) else FakeButton(onClick = {}, style = StyleB)
                    // Passing a Signal object itself
                    FakeTextField(value = textSignal)
                    // Reactive read inside @Ui trailing lambda
                    FakeBox(FakeModifier.background(1)) { Leaf(if (active) "on" else "off") }
                    // Reactive write inside non-inline onClick callback
                    FakeButton(onClick = { active = !active }, style = StyleA)
                    // Live argument of a value-returning @Ui call, even in a val
                    val measured = Measured(if (active) 1 else 2)
                    Leaf("${'$'}measured")
                }
                """
                    .trimIndent()
            )
        val found =
            Regex("""\[(CR\d{4})]""").findAll(result.messages).map { it.groupValues[1] }.toList()
        assertEquals(emptyList(), found, result.messages)
        assertTrue(result.ok, result.messages)
    }
}
