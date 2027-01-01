package crow.lens

import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.ui.Box
import crow.ui.Modifier
import crow.ui.dp
import crow.ui.fillMaxWidth
import crow.ui.node.LNode
import crow.ui.test.HeadlessApp
import crow.ui.test.headless
import crow.ui.width
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The clear lens of the switch, the slider and the segmented control. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LiquidControlsTest {
    private fun lenses(app: HeadlessApp): Int {
        fun count(node: LNode): Int =
            (if (glassStyleOf(node) != null) 1 else 0) +
                (0 until node.childCount).sumOf { count(node.child(it)) }
        return count(app.root)
    }

    @Test
    fun aSwitchIsDraggedOverAndStaysWhenPulledPastItsEnd() {
        var on by signal(false)
        val calls = ArrayList<Boolean>()
        headless(density = 1f) {
                LensTheme {
                    Switch(
                        on,
                        onCheckedChange = {
                            calls += it
                            on = it
                        },
                    )
                }
            }
            .use { app ->
                app.settle()
                app.drag(fromXDp = 20f, fromYDp = 14f, toXDp = 60f, toYDp = 14f)
                assertEquals(listOf(true), calls)
                app.settle()
                // Pulled past its end, it gives and comes back.
                app.drag(fromXDp = 40f, fromYDp = 14f, toXDp = 90f, toYDp = 14f)
                assertEquals(listOf(true), calls)
                assertTrue(on)
            }
    }

    @Test
    fun aDisabledSwitchCannotBeDragged() {
        var changes = 0
        headless(density = 1f) {
                LensTheme { Switch(false, onCheckedChange = { changes++ }, enabled = false) }
            }
            .use { app ->
                app.settle()
                app.drag(fromXDp = 20f, fromYDp = 14f, toXDp = 60f, toYDp = 14f)
                assertEquals(0, changes)
            }
    }

    @Test
    fun aSwitchLiftsItsLensOnTheWayOverAndPutsItAway() {
        var on by signal(false)
        headless(density = 1f) { LensTheme { Switch(on, onCheckedChange = { on = it }) } }
            .use { app ->
                app.settle()
                assertEquals(0, lenses(app), "at rest the thumb is a plain pill")
                app.tap(20f, 14f)
                app.frames(5)
                assertEquals(1, lenses(app), "on its way it's a lens")
                app.settle()
                assertEquals(0, lenses(app))
            }
    }

    @Test
    fun aTappedSegmentIsReachedThroughTheLens() {
        var selected by signal(0)
        headless(density = 1f) {
                LensTheme {
                    SegmentedControl(
                        listOf("Day", "Week", "Month"),
                        selected,
                        onSelect = { selected = it },
                        Modifier.width(300.dp),
                    )
                }
            }
            .use { app ->
                app.settle()
                assertEquals(0, lenses(app))
                app.tap("Month")
                app.frames(6)
                assertEquals(2, selected)
                assertEquals(1, lenses(app))
                app.settle()
                assertEquals(0, lenses(app))
            }
    }

    @Test
    fun movingGlassGetsLongerAndRunsUpOnItselfAsItStops() {
        var speed by signal(0f)
        lateinit var stretch: Stretch
        headless(density = 1f) {
                stretch = Stretch(1f) { speed }
                Box(Modifier.fillMaxWidth())
            }
            .use { app ->
                app.settle()
                assertEquals(1f, stretch.x)
                speed = -2000f
                app.settle()
                assertEquals(1.09f, stretch.x, 0.01f)
                assertEquals(0.89f, stretch.y, 0.01f)
                speed = 0f
                var narrowest = 1f
                var tallest = 1f
                repeat(40) {
                    app.frame()
                    narrowest = minOf(narrowest, stretch.x)
                    tallest = maxOf(tallest, stretch.y)
                }
                assertTrue(narrowest < 0.93f, "narrower than at rest: $narrowest")
                assertTrue(tallest > 1.06f, "and taller: $tallest")
                app.settle()
                assertEquals(1f, stretch.x, 0.01f)
            }
    }
}
