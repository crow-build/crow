package crow.compiler

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Verifies K2 `CR1001` diagnostics and reactive `@Ui` lowering ergonomics with
 * `crow.state.StateMachine` (Track 2 Review §3 binding decision).
 */
class StateMachineCompilerTest {

    private val harness =
        """
        import crow.runtime.*
        import crow.signals.*
        import crow.state.*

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
            val live = liveProp(text)
            if (live != null) {
                renderEffect({ live.get() }) { v, _ -> scope.log += scope.name + ":" + v }
            } else {
                scope.log += scope.name + ":" + text
            }
        }

        sealed interface CheckoutState {
            data object Idle : CheckoutState
            data object Submitting : CheckoutState
            data class Confirmed(val orderId: String) : CheckoutState
        }

        sealed interface CheckoutEvent {
            data object Submit : CheckoutEvent
            data class Finish(val id: String) : CheckoutEvent
        }
        """
            .trimIndent()

    @Test
    fun stateMachineUiPatternsCompileWithoutFalsePositiveCr1001AndUpdateReactively() {
        val result =
            TestCompiler.compile(
                    "state-machine-ui",
                    mapOf(
                        "Harness.kt" to harness,
                        "App.kt" to
                            """
                            import crow.runtime.*
                            import crow.signals.*
                            import crow.state.*

                            // StateMachine implements Read<S>, so no @Once annotation is needed on the parameter.
                            @Ui fun CheckoutView(machine: StateMachine<CheckoutState, CheckoutEvent>) {
                                // 1. Expression-position `when (val s = machine.state)` inside a @Ui argument:
                                //    lowers into a live Prop getter with zero CR1001 diagnostics.
                                Leaf(
                                    when (val s = machine.state) {
                                        is CheckoutState.Idle -> "idle"
                                        is CheckoutState.Submitting -> "submitting"
                                        is CheckoutState.Confirmed -> "order:" + s.orderId
                                    },
                                )

                                // 2. Derived delegate using `when (val s = machine.state)`:
                                val badge by {
                                    when (val s = machine.state) {
                                        is CheckoutState.Confirmed -> "done"
                                        else -> "open"
                                    }
                                }
                                Leaf(badge)

                                // 3. Subjectless `when` reading `machine.stateSignal.value` for reactive UI branches:
                                when {
                                    machine.stateSignal.value is CheckoutState.Submitting -> Leaf("spinner")
                                    machine.stateSignal.value is CheckoutState.Confirmed -> Leaf("receipt")
                                    else -> Leaf("pay")
                                }
                            }

                            fun run(): List<String> {
                                val log = mutableListOf<String>()
                                lateinit var machine: StateMachine<CheckoutState, CheckoutEvent>
                                val dispose = root { d ->
                                    machine = stateMachine<CheckoutState, CheckoutEvent>(initial = CheckoutState.Idle) {
                                        state<CheckoutState.Idle> {
                                            on<CheckoutEvent.Submit> { transitionTo(CheckoutState.Submitting) }
                                        }
                                        state<CheckoutState.Submitting> {
                                            on<CheckoutEvent.Finish> { e -> transitionTo(CheckoutState.Confirmed(e.id)) }
                                        }
                                    }
                                    invokeUi({ CheckoutView(machine) }, Rec("root", log))
                                    d
                                }
                                flush()
                                log += "--"
                                machine.send(CheckoutEvent.Submit)
                                flush()
                                log += "--"
                                machine.send(CheckoutEvent.Finish("42"))
                                flush()
                                dispose()
                                return log
                            }
                            """
                                .trimIndent(),
                    ),
                )
                .assertOk()

        val diagCodes =
            Regex("""\[(CR\d{4})]""").findAll(result.messages).map { it.groupValues[1] }.toList()
        assertEquals(emptyList(), diagCodes, result.messages)

        @Suppress("UNCHECKED_CAST") val log = result.call("AppKt", "run") as List<String>
        assertEquals(
            listOf(
                "root:idle",
                "root:open",
                "clear root/0",
                "root/0:pay",
                "--",
                "root:submitting",
                "clear root/0",
                "root/0:spinner",
                "--",
                "root:order:42",
                "root:done",
                "clear root/0",
                "root/0:receipt",
            ),
            log,
        )
    }

    @Test
    fun cr1001StillCatchesFrozenReadsOfStateMachineValueAndStateSignal() {
        val result =
            TestCompiler.compile(
                "state-machine-cr1001",
                mapOf(
                    "Harness.kt" to harness,
                    "App.kt" to
                        """
                        import crow.runtime.*
                        import crow.signals.*
                        import crow.state.*

                        @Ui fun FrozenReads(machine: StateMachine<CheckoutState, CheckoutEvent>) {
                            val frozenValue = machine.value              // CR1001: StateMachine implements Read
                            val frozenSignal = machine.stateSignal.value // CR1001: Read.value in a val
                            val explicit = untrack { machine.value }     // OK: explicit untrack
                            Leaf("${'$'}frozenValue ${'$'}frozenSignal ${'$'}explicit")
                        }
                        """
                            .trimIndent(),
                ),
            )
        val diagCodes =
            Regex("""\[(CR\d{4})]""").findAll(result.messages).map { it.groupValues[1] }.toList()
        assertEquals(listOf("CR1001", "CR1001"), diagCodes, result.messages)
    }
}
