@file:OptIn(crow.signals.SignalInspection::class)

package crow.ui

import crow.runtime.Once
import crow.runtime.Ui
import crow.signals.Signal
import crow.signals.signal
import crow.signals.subscriberCount
import crow.ui.node.TextNode
import crow.ui.test.headless
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * End-to-end headless runtime tests for `@Ui` lambdas stored in local `val` and `var` variables:
 * direct invocation, passing to inline/fused and non-inline `@Ui` slots, capture inside another
 * `@Ui` lambda, conditional selection, parameterized locals, fine-grained updates (zero
 * recomposition), and zero subscriber leaks on unmount.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LocalUiLambdaHeadlessTest {

    @Ui
    private fun CardSlot(content: @Ui () -> Unit) {
        Box(Modifier.padding(4.dp)) { content() }
    }

    @Ui
    private fun LocalUsesScreen(
        count: Signal<Int>,
        labelSig: Signal<String>,
        @Once pickA: Boolean,
        @Once onBodyRun: () -> Unit,
        @Once onRowRun: () -> Unit,
        @Once onButtonTap: () -> Unit,
    ) {
        val content: @Ui () -> Unit = {
            onBodyRun()
            ButtonBase(onClick = onButtonTap) {
                Text("Count: ${count.value}")
            }
        }
        val row: @Ui (String) -> Unit = { label ->
            onRowRun()
            Text("Row: $label")
        }
        val chosen: @Ui () -> Unit =
            if (pickA) {
                { Text("Chosen: A") }
            } else {
                { Text("Chosen: B") }
            }
        var mutableSlot: @Ui () -> Unit = { Text("Initial") }
        mutableSlot = { Text("Mutable: ${count.value}") }

        Column(Modifier.fillMaxSize()) {
            // Direct invocation
            content()
            // Passed directly to non-inline slot, inline slot, and fused-modifier inline slot
            CardSlot(content = content)
            Box(content = content)
            Box(Modifier.padding(2.dp), content = content)
            // Captured by another @Ui lambda
            Box { content() }
            // Conditional local, parameterized local, and reassigned local var
            chosen()
            row(labelSig.value)
            mutableSlot()
        }
    }

    @Test
    fun localValAndVarRenderAndUpdateInPlaceWithoutRecomposition() {
        val count = signal(1)
        val labelSig = signal("alpha")
        var bodyRuns = 0
        var rowRuns = 0
        var taps = 0

        headless(widthDp = 320, heightDp = 640, density = 1f) {
                LocalUsesScreen(
                    count = count,
                    labelSig = labelSig,
                    pickA = true,
                    onBodyRun = { bodyRuns++ },
                    onRowRun = { rowRuns++ },
                    onButtonTap = { taps++ },
                )
            }
            .use { app ->
                app.settle()
                assertEquals(
                    5,
                    bodyRuns,
                    "content() mounted 5 times (direct, CardSlot, Box, fused Box, captured)",
                )
                assertEquals(1, rowRuns, "row() mounted once")
                assertEquals(5, app.findAll { it is TextNode && it.text == "Count: 1" }.size)
                assertNotNull(app.findOrNull("Chosen: A"))
                assertNotNull(app.findOrNull("Row: alpha"))
                assertNotNull(app.findOrNull("Mutable: 1"))
                assertNull(app.findOrNull("Initial"))

                // Tapping the button built inside the local @Ui val fires its click handler.
                app.tap("Count: 1")
                app.settle()
                assertEquals(1, taps)

                // Reactive updates change only the bound Text leaves; the local lambdas do not
                // re-run.
                count.value = 42
                labelSig.value = "beta"
                app.settle()
                assertEquals(5, bodyRuns, "updating count must not re-run the local @Ui lambda")
                assertEquals(
                    1,
                    rowRuns,
                    "updating row's argument must not re-run the parameterized @Ui local",
                )
                assertEquals(5, app.findAll { it is TextNode && it.text == "Count: 42" }.size)
                assertNotNull(app.findOrNull("Row: beta"))
                assertNotNull(app.findOrNull("Mutable: 42"))
                assertEquals(6, subscriberCount(count), "5 content() texts + 1 mutableSlot() text")
                assertEquals(1, subscriberCount(labelSig))
            }

        assertEquals(0, subscriberCount(count), "unmounting must release all count subscribers")
        assertEquals(0, subscriberCount(labelSig), "unmounting must release all label subscribers")
    }

    @Test
    fun localUiLambdaInConditionalBranchDisposesAllSubscriptionsOnUnmount() {
        val show = signal(true)
        val label = signal("v1")

        headless(widthDp = 320, heightDp = 320, density = 1f) {
                val outer: @Ui () -> Unit = { Text("Outer: ${label.value}") }
                Column(Modifier.fillMaxSize()) {
                    if (show.value) {
                        outer()
                        val inner: @Ui () -> Unit = { Text("Inner: ${label.value}") }
                        inner()
                    }
                }
            }
            .use { app ->
                app.settle()
                assertNotNull(app.findOrNull("Outer: v1"))
                assertNotNull(app.findOrNull("Inner: v1"))
                assertEquals(2, subscriberCount(label))

                label.value = "v2"
                app.settle()
                assertNotNull(app.findOrNull("Outer: v2"))
                assertNotNull(app.findOrNull("Inner: v2"))

                // Unmount the branch: both the captured outer local and inner local must lose
                // subscriptions.
                show.value = false
                app.settle()
                assertNull(app.findOrNull("Outer: v2"))
                assertNull(app.findOrNull("Inner: v2"))
                assertEquals(
                    0,
                    subscriberCount(label),
                    "disposed branch must not leak local @Ui lambda subscriptions",
                )

                // Remount: picks up the latest signal value cleanly.
                label.value = "v3"
                show.value = true
                app.settle()
                assertNotNull(app.findOrNull("Outer: v3"))
                assertNotNull(app.findOrNull("Inner: v3"))
                assertEquals(2, subscriberCount(label))
            }

        assertEquals(0, subscriberCount(label))
        assertEquals(0, subscriberCount(show))
    }
}
