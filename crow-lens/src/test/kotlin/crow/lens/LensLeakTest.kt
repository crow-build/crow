@file:OptIn(crow.signals.SignalInspection::class)

package crow.lens

import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.signals.subscriberCount
import crow.symbols.Symbols
import crow.symbols.rounded.Home
import crow.symbols.rounded.Search
import crow.ui.AnchorRef
import crow.ui.Box
import crow.ui.Column
import crow.ui.Modifier
import crow.ui.SwipeToDismissState
import crow.ui.Text
import crow.ui.anchor
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.height
import crow.ui.node.LNode
import crow.ui.padding
import crow.ui.size
import crow.ui.test.headless
import kotlin.test.assertEquals
import kotlin.time.Duration
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class LensLeakTest {

    private fun countNodes(node: LNode): Int {
        var total = 1
        for (i in 0 until node.childCount) total += countNodes(node.child(i))
        return total
    }

    @Test
    fun allSeventeenLensComponentsLeaveZeroSubscribersAndZeroNodesAfterUnmount() {
        val show = signal(false)
        val dark = signal(false)
        val accent = signal(LensColors.Blue)
        val enabled = signal(true)
        val checked = signal(false)
        val selectedIdx = signal(0)
        val sliderVal = signal(0.4f)
        val stepVal = signal(3)
        val progressVal = signal(0.6f)
        val inputVal = signal("Ada")
        val searchVal = signal("query")
        val otpVal = signal("12")
        val popoverOpen = signal(true)
        val errorMsg = signal<String?>(null)
        val anchorRef = AnchorRef()
        val swipeState = SwipeToDismissState()
        val toasterState = ToasterState()
        toasterState.toast("Saved", duration = Duration.INFINITE)

        headless(widthDp = 360, heightDp = 900, density = 1f) {
                LensTheme(dark = dark.value, accent = accent.value) {
                    Box(Modifier.fillMaxSize()) {
                        Box(Modifier.size(40.dp).anchor(anchorRef))
                        if (show.value) {
                            Column(Modifier.fillMaxWidth().padding(8.dp)) {
                                // 1. Button
                                Button(onClick = {}, enabled = enabled.value) { Text("Go") }
                                // 2. Switch
                                Switch(
                                    checked = checked.value,
                                    onCheckedChange = { checked.value = it },
                                    enabled = enabled.value,
                                )
                                // 3. SegmentedControl
                                SegmentedControl(
                                    options = listOf("A", "B"),
                                    selected = selectedIdx.value,
                                    onSelect = { selectedIdx.value = it },
                                )
                                // 4. TabBar
                                TabBar(
                                    items =
                                        listOf(
                                            TabItem("Home", Symbols.Rounded.Home),
                                            TabItem("Search", Symbols.Rounded.Search),
                                        ),
                                    selected = selectedIdx.value,
                                    onSelect = { selectedIdx.value = it },
                                )
                                // 5. Slider
                                Slider(
                                    value = sliderVal.value,
                                    onValueChange = { sliderVal.value = it },
                                    enabled = enabled.value,
                                )
                                // 6. Stepper
                                Stepper(
                                    value = stepVal.value,
                                    onValueChange = { stepVal.value = it },
                                    enabled = enabled.value,
                                )
                                // 7. Checkbox
                                Checkbox(
                                    checked = checked.value,
                                    onCheckedChange = { checked.value = it },
                                    enabled = enabled.value,
                                    label = "Agree",
                                )
                                // 8. RadioItem
                                RadioItem(
                                    selected = checked.value,
                                    onClick = { checked.value = true },
                                    enabled = enabled.value,
                                    label = "Opt 1",
                                )
                                // 9. ProgressBar (determinate + indeterminate)
                                ProgressBar(
                                    progress = { progressVal.value },
                                    modifier = Modifier.fillMaxWidth(),
                                )
                                ProgressBar(modifier = Modifier.fillMaxWidth())
                                // 10. ActivityIndicator
                                ActivityIndicator()
                                // 11. TextField (Input)
                                Input(
                                    value = inputVal,
                                    enabled = enabled.value,
                                    error = errorMsg.value,
                                )
                                // 12. SearchField
                                SearchField(value = searchVal, enabled = enabled.value)
                                // 13. OtpInput
                                OtpInput(
                                    length = 4,
                                    value = otpVal,
                                    enabled = enabled.value,
                                    error = errorMsg.value,
                                )
                                // 14. Skeleton
                                Skeleton(Modifier.fillMaxWidth().height(16.dp))
                                // 15. SwipeToDismissRow
                                SwipeToDismissRow(state = swipeState) { Text("Swipeable") }
                                // 16. ToastHost (Toaster)
                                Toaster(toasterState)
                                // 17. Popover
                                Popover(
                                    expanded = popoverOpen.value,
                                    onDismissRequest = { popoverOpen.value = false },
                                    anchor = anchorRef,
                                ) {
                                    Text("Pop content")
                                }
                            }
                        }
                    }
                }
            }
            .use { app ->
                app.settle()
                val baselineNodes = countNodes(app.root)
                val baselineDarkSubs = subscriberCount(dark)
                val baselineAccentSubs = subscriberCount(accent)

                // Warm up once so OverlayHost attaches its permanent empty window overlay layer
                // node,
                // then record steady-state baseline and verify subsequent mount/unmount cycles leak
                // 0 nodes
                // and 0 signal subscribers across all 17 Lens components.
                show.value = true
                app.frames(10)
                show.value = false
                app.frames(10)
                app.settle()

                val steadyNodes = countNodes(app.root)
                assertEquals(
                    baselineNodes + 1,
                    steadyNodes,
                    "Only OverlayHost's reusable empty layer node may remain after first overlay cycle",
                )
                assertEquals(
                    baselineDarkSubs,
                    subscriberCount(dark),
                    "dark signal must return to baseline subscriber count after warmup",
                )
                assertEquals(
                    baselineAccentSubs,
                    subscriberCount(accent),
                    "accent signal must return to baseline subscriber count after warmup",
                )

                repeat(5) {
                    show.value = true
                    app.frames(6)
                    show.value = false
                    app.frames(6)
                    app.settle()
                }

                assertEquals(
                    steadyNodes,
                    countNodes(app.root),
                    "Node count must not grow after repeated mount/unmount of all 17 Lens components",
                )
                assertEquals(
                    baselineDarkSubs,
                    subscriberCount(dark),
                    "dark signal must return to baseline subscriber count",
                )
                assertEquals(
                    baselineAccentSubs,
                    subscriberCount(accent),
                    "accent signal must return to baseline subscriber count",
                )

                val signalsToCheck =
                    listOf(
                        "enabled" to enabled,
                        "checked" to checked,
                        "selectedIdx" to selectedIdx,
                        "sliderVal" to sliderVal,
                        "stepVal" to stepVal,
                        "progressVal" to progressVal,
                        "inputVal" to inputVal,
                        "searchVal" to searchVal,
                        "otpVal" to otpVal,
                        "popoverOpen" to popoverOpen,
                        "errorMsg" to errorMsg,
                    )
                for ((name, sig) in signalsToCheck) {
                    assertEquals(0, subscriberCount(sig), "$name leaked a subscriber after unmount")
                }
            }
        toasterState.close()
    }
}
