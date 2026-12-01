package crow.compiler

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Optional `@Ui` slots (`leadingIcon: (@Ui () -> Unit)? = null`), as Compose's components take
 * them: every way Kotlin lets you call a nullable function value must reach the lowered `(UiScope)
 * -> Unit`, not a `Function0` cast that fails at run time.
 */
class NullableSlotTest {
    @Test
    fun nullableSlotsWorkAfterASmartCastASafeCallANotNullAssertionOrWhenPassedOn() {
        val result =
            TestCompiler.compile(
                    "nullable-slots",
                    mapOf(
                        "App.kt" to
                            """
                            import crow.runtime.*
                            import crow.signals.*

                            class Rec(val log: MutableList<String>) : UiScope

                            @Ui fun Label(text: String) { (currentUiScope() as Rec).log += untrack { text } }

                            @Ui fun SmartCast(slot: (@Ui () -> Unit)? = null) {
                                if (slot != null) slot()
                            }

                            @Ui fun SafeCall(slot: (@Ui () -> Unit)? = null) {
                                slot?.invoke()
                            }

                            @Ui fun NotNull(slot: (@Ui () -> Unit)?) {
                                slot!!()
                            }

                            @Ui fun Wrap(content: @Ui () -> Unit) { content() }

                            @Ui fun Forward(slot: (@Ui () -> Unit)? = null) {
                                if (slot != null) Wrap(slot)
                            }

                            @Ui fun Intrinsic(slot: (@Ui () -> Unit)? = null) {
                                if (slot != null) invokeUi(slot, currentUiScope())
                            }

                            @Ui fun WithArg(slot: (@Ui (String) -> Unit)? = null) {
                                if (slot != null) slot("arg")
                            }

                            fun run(): List<String> {
                                val log = mutableListOf<String>()
                                root {
                                    invokeUi({
                                        SmartCast { Label("smart") }
                                        SmartCast()
                                        SafeCall { Label("safe") }
                                        SafeCall()
                                        NotNull { Label("notnull") }
                                        WithArg { v -> Label("with " + v) }
                                        Forward { Label("forward") }
                                        Intrinsic { Label("intrinsic") }
                                    }, Rec(log))
                                }
                                return log
                            }
                            """
                                .trimIndent()
                    ),
                )
                .assertOk()
        assertEquals(
            listOf("smart", "safe", "notnull", "with arg", "forward", "intrinsic"),
            result.call("AppKt", "run"),
        )
    }

    @Test
    fun aUiLambdaReachesASlotThroughIfWhenOrElvis() {
        // Kotlin gives each branch the slot's expected type (Compose infers @Composable the same
        // way), so a lambda inside the branch is a @Ui lambda too.
        val result =
            TestCompiler.compile(
                    "slots-through-branches",
                    mapOf(
                        "App.kt" to
                            """
                            import crow.runtime.*
                            import crow.signals.*

                            class Rec(val log: MutableList<String>) : UiScope

                            @Ui fun Label(text: String) { (currentUiScope() as Rec).log += untrack { text } }

                            @Ui fun Slot(action: (@Ui () -> Unit)? = null) {
                                if (action != null) action()
                            }

                            @Ui fun ViaIf(@Once flag: Boolean) {
                                Slot(action = if (flag) { { Label("if") } } else null)
                            }

                            @Ui fun ViaWhen(@Once n: Int) {
                                Slot(action = when { n == 0 -> { { Label("when zero") } }; else -> { { Label("when other") } } })
                            }

                            @Ui fun ViaElvis(given: (@Ui () -> Unit)? = null) {
                                Slot(action = given ?: { Label("elvis") })
                            }

                            @Ui fun ViaSmartCast(given: (@Ui () -> Unit)? = null) {
                                Slot(action = if (given != null) given else { { Label("smart default") } })
                            }

                            fun run(): List<String> {
                                val log = mutableListOf<String>()
                                root {
                                    invokeUi({
                                        ViaIf(true)
                                        ViaIf(false)
                                        ViaWhen(0)
                                        ViaWhen(1)
                                        ViaElvis()
                                        ViaElvis { Label("given") }
                                        ViaSmartCast()
                                        ViaSmartCast { Label("smart given") }
                                    }, Rec(log))
                                }
                                return log
                            }
                            """
                                .trimIndent()
                    ),
                )
                .assertOk()
        assertEquals(
            listOf(
                "if",
                "when zero",
                "when other",
                "elvis",
                "given",
                "smart default",
                "smart given",
            ),
            result.call("AppKt", "run"),
        )
    }
}
