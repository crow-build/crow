package crow.ui

import crow.motion.FrameClock
import crow.motion.Motion
import crow.motion.Spring
import crow.signals.flush
import crow.signals.getValue
import crow.signals.onCleanup
import crow.signals.setValue
import crow.signals.signal
import crow.ui.node.LNode
import crow.ui.test.headless
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Unit tests for [AnimatedContent], [ContentTransform], [EnterTransition], [ExitTransition],
 * [SizeTransform], and [Crossfade]:
 * - no animation on initial mount
 * - fade, slide, scale, expand/shrink specs and `+` composition
 * - inert exit ghosts (no input while leaving, state preserved, disposed on settle)
 * - `SizeTransform` container resize animation and `using null`
 * - `targetContentZIndex` draw order (above and below exiting content)
 * - interruptible retargeting (revives exiting entry with state and velocity intact)
 * - rapid sequences of state changes (never two live copies of the same state key)
 * - `contentKey` grouping and `Crossfade`
 */
@RunWith(RobolectricTestRunner::class)
class AnimatedContentTest {

    private fun contentSlotsOf(container: LNode): List<LNode> =
        container.children?.filter { !it.isAnchor } ?: emptyList()

    private val LNode.testAlpha: Float
        get() = layerProperties()[0]

    private val LNode.testTx: Float
        get() = layerProperties()[1]

    private val LNode.testTy: Float
        get() = layerProperties()[2]

    private val LNode.testScaleX: Float
        get() = layerProperties()[3]

    private fun containerOf(app: crow.ui.test.HeadlessApp): LNode =
        app.host.root!!.children!!.single()

    @Test
    fun crossfadeDoesNotInstallClippingDrawCallbacks() {
        var state by signal(false)
        headless(widthDp = 300, heightDp = 300, density = 1f) {
                Crossfade(state) { Box(Modifier.size(80.dp)) {} }
            }
            .use { app ->
                val container = containerOf(app)
                state = true
                flush()
                app.frame()
                assertEquals(2, contentSlotsOf(container).size)
                assertTrue(container.extOrNull?.drawWithContent == null)
                assertTrue(contentSlotsOf(container).all { it.extOrNull?.drawWithContent == null })
            }
    }

    @Test
    fun subpixelSizeChangesLeaveLayoutCleanUntilAPixelChanges() {
        var big by signal(false)
        headless(widthDp = 300, heightDp = 300, density = 1f) {
                AnimatedContent(
                    targetState = big,
                    transitionSpec = {
                        fadeIn() togetherWith fadeOut() using
                            SizeTransform { _, _ -> Spring(1000.milliseconds) }
                    },
                ) { larger ->
                    Box(Modifier.size(if (larger) 81.dp else 80.dp)) {}
                }
            }
            .use { app ->
                val container = containerOf(app)
                val previous = Motion.clock
                var tick: ((Long) -> Unit)? = null
                try {
                    Motion.clock = FrameClock { tick = it }
                    big = true
                    flush()
                    app.frame(0)
                    assertFalse(container.isLayoutDirty)
                    checkNotNull(tick)(1_000_000_000L)
                    flush()
                    assertFalse(container.isLayoutDirty)
                    repeat(100) { frame ->
                        val next = tick
                        tick = null
                        next?.invoke(1_000_000_000L + (frame + 1) * 16_666_667L)
                    }
                    assertTrue(container.isLayoutDirty)
                    app.frame(0)
                    assertEquals(81, container.measuredWidth)
                } finally {
                    Motion.clock = previous
                }
            }
    }

    @Test
    fun firstFrameMountsImmediatelyWithoutAnimation() {
        var state by signal("A")
        var mounts = 0
        headless(widthDp = 300, heightDp = 300, density = 1f) {
                AnimatedContent(state) { value ->
                    mounts++
                    Box(Modifier.size(100.dp, 50.dp)) {
                        Text(value)
                    }
                }
            }
            .use { app ->
                assertEquals(1, mounts)
                val container = containerOf(app)
                assertEquals(100, container.measuredWidth)
                assertEquals(50, container.measuredHeight)
                val slots = contentSlotsOf(container)
                assertEquals(1, slots.size)
                assertEquals(1f, slots[0].testAlpha, 0.001f)
                assertEquals(1f, slots[0].testScaleX, 0.001f)
                assertEquals(0f, slots[0].testTx, 0.001f)
                assertEquals(0f, slots[0].testTy, 0.001f)
                assertFalse(slots[0].isInert)
            }
    }

    @Test
    fun fadeTransitionKeepsExitingContentAsInertGhostUntilSettled() {
        var state by signal("A")
        var aClicks = 0
        var bClicks = 0
        var aDisposed = false
        var aMounts = 0
        var bMounts = 0

        headless(widthDp = 300, heightDp = 300, density = 1f) {
                AnimatedContent(
                    targetState = state,
                    transitionSpec = {
                        fadeIn(Spring(300.milliseconds)) togetherWith
                            fadeOut(Spring(300.milliseconds)) using
                            null
                    },
                ) { value ->
                    if (value == "A") {
                        aMounts++
                        onCleanup { aDisposed = true }
                        Box(Modifier.size(120.dp, 60.dp).clickable { aClicks++ }) {
                            Text("Screen A")
                        }
                    } else {
                        bMounts++
                        Box(Modifier.size(120.dp, 60.dp).clickable { bClicks++ }) {
                            Text("Screen B")
                        }
                    }
                }
            }
            .use { app ->
                app.tap(60f, 30f)
                assertEquals(1, aClicks)

                state = "B"
                flush()
                app.frame()

                val container = containerOf(app)
                val slots = contentSlotsOf(container)
                assertEquals(
                    2,
                    slots.size,
                    "Both exiting ghost A and entering B should be mounted mid-transition",
                )
                assertEquals(1, aMounts, "A must not remount")
                assertEquals(1, bMounts, "Only B should mount")
                assertFalse(aDisposed, "A should stay mounted while exiting")

                // Slot 0 is A (exiting ghost, inert), slot 1 is B (entering, active).
                val slotA = slots[0]
                val slotB = slots[1]
                assertTrue(slotA.isInert, "Exiting ghost must be inert")
                assertFalse(slotB.isInert, "Entering content must accept input")
                assertTrue(
                    slotA.testAlpha in 0.01f..0.99f,
                    "Exiting alpha should be mid-fade, was ${slotA.testAlpha}",
                )
                assertTrue(
                    slotB.testAlpha in 0.01f..0.99f,
                    "Entering alpha should be mid-fade, was ${slotB.testAlpha}",
                )

                // Tapping while A is exiting hits B, never the inert ghost A.
                app.tap(60f, 30f)
                assertEquals(1, aClicks, "Inert exit ghost must not receive taps")
                assertEquals(1, bClicks, "Entering content must receive taps")

                app.settle()
                assertTrue(aDisposed, "A should be disposed after exit settles")
                val settledSlots = contentSlotsOf(container)
                assertEquals(1, settledSlots.size)
                assertEquals(1f, settledSlots[0].testAlpha, 0.001f)
                assertFalse(settledSlots[0].isInert)
            }
    }

    @Test
    fun combinableFadeSlideAndScaleSpecsAnimateTogether() {
        var page by signal(0)
        headless(widthDp = 300, heightDp = 300, density = 1f) {
                AnimatedContent(
                    targetState = page,
                    transitionSpec = {
                        (fadeIn(Spring(300.milliseconds), initialAlpha = 0f) +
                            slideInHorizontally(Spring(300.milliseconds)) { it } +
                            scaleIn(Spring(300.milliseconds), initialScale = 0.8f)) togetherWith
                            (fadeOut(Spring(300.milliseconds), targetAlpha = 0f) +
                                slideOutHorizontally(Spring(300.milliseconds)) { -it } +
                                scaleOut(Spring(300.milliseconds), targetScale = 0.8f)) using
                            null
                    },
                ) { value ->
                    Box(Modifier.size(100.dp, 60.dp)) {
                        Text("Page $value")
                    }
                }
            }
            .use { app ->
                val container = containerOf(app)
                page = 1
                flush()
                app.frame() // mounts page 1, measures 100x60, starts slide from +100px
                app.frame() // advances one animation tick

                val slots = contentSlotsOf(container)
                assertEquals(2, slots.size)
                val exiting = slots[0]
                val entering = slots[1]

                // Exiting moves left toward -100, shrinks toward 0.8, fades toward 0.
                assertTrue(exiting.testTx < -1f, "Exiting tx=${exiting.testTx}")
                assertTrue(
                    exiting.testScaleX < 0.995f && exiting.testScaleX > 0.8f,
                    "Exiting scale=${exiting.testScaleX}",
                )
                assertTrue(
                    exiting.testAlpha < 0.99f && exiting.testAlpha > 0f,
                    "Exiting alpha=${exiting.testAlpha}",
                )

                // Entering comes from +100 toward 0, grows from 0.8 toward 1, fades from 0 toward
                // 1.
                assertTrue(
                    entering.testTx > 1f && entering.testTx < 100f,
                    "Entering tx=${entering.testTx}",
                )
                assertTrue(
                    entering.testScaleX > 0.8f && entering.testScaleX < 0.999f,
                    "Entering scale=${entering.testScaleX}",
                )
                assertTrue(
                    entering.testAlpha > 0f && entering.testAlpha < 0.99f,
                    "Entering alpha=${entering.testAlpha}",
                )

                app.settle()
                val finalSlots = contentSlotsOf(container)
                assertEquals(1, finalSlots.size)
                assertEquals(0f, finalSlots[0].testTx, 0.5f)
                assertEquals(1f, finalSlots[0].testScaleX, 0.002f)
                assertEquals(1f, finalSlots[0].testAlpha, 0.005f)
            }
    }

    @Test
    fun expandAndShrinkAnimateSlotBounds() {
        var expanded by signal(false)
        headless(widthDp = 300, heightDp = 300, density = 1f) {
                AnimatedContent(
                    targetState = expanded,
                    transitionSpec = {
                        expandVertically(Spring(300.milliseconds)) togetherWith
                            shrinkVertically(Spring(300.milliseconds)) using
                            null
                    },
                ) { isExpanded ->
                    Box(Modifier.size(120.dp, if (isExpanded) 160.dp else 40.dp)) {
                        Text(if (isExpanded) "Expanded" else "Compact")
                    }
                }
            }
            .use { app ->
                val container = containerOf(app)
                assertEquals(40, container.measuredHeight)

                expanded = true
                flush()
                app.frames(4)

                val slots = contentSlotsOf(container)
                assertEquals(2, slots.size)
                val exiting = slots[0]
                val entering = slots[1]
                assertTrue(
                    exiting.measuredHeight in 1..39,
                    "Shrinking slot should be between 1 and 39, was ${exiting.measuredHeight}",
                )
                assertTrue(
                    entering.measuredHeight in 1..159,
                    "Expanding slot should be between 1 and 159, was ${entering.measuredHeight}",
                )

                app.settle()
                assertEquals(160, container.measuredHeight)
                assertEquals(1, contentSlotsOf(container).size)
            }
    }

    @Test
    fun sizeTransformAnimatesContainerSizeSmoothly() {
        var big by signal(false)
        headless(widthDp = 300, heightDp = 300, density = 1f) {
                AnimatedContent(
                    targetState = big,
                    transitionSpec = {
                        fadeIn(Spring(250.milliseconds)) togetherWith
                            fadeOut(Spring(250.milliseconds)) using
                            SizeTransform(clip = true) { _, _ -> Spring(350.milliseconds) }
                    },
                ) { isBig ->
                    Box(Modifier.size(if (isBig) 200.dp else 80.dp, if (isBig) 160.dp else 40.dp)) {
                        Text(if (isBig) "Large" else "Small")
                    }
                }
            }
            .use { app ->
                val container = containerOf(app)
                assertEquals(80, container.measuredWidth)
                assertEquals(40, container.measuredHeight)

                big = true
                flush()
                app.frame() // starts SizeTransform on first measure of big
                app.frames(4)

                val midW = container.measuredWidth
                val midH = container.measuredHeight
                assertTrue(midW in 81..199, "Container width should be mid-animation, was $midW")
                assertTrue(midH in 41..159, "Container height should be mid-animation, was $midH")

                // Interrupt mid-resize back to small: should retarget from (midW, midH) without
                // jumping to 200x160.
                big = false
                flush()
                app.frame()
                assertTrue(
                    container.measuredWidth < 200,
                    "Interrupted resize must not jump to old target",
                )
                assertTrue(
                    container.measuredHeight < 160,
                    "Interrupted resize must not jump to old target",
                )

                app.settle()
                assertEquals(80, container.measuredWidth)
                assertEquals(40, container.measuredHeight)
            }
    }

    @Test
    fun targetContentZIndexControlsDrawOrder() {
        var state by signal(0)
        headless(widthDp = 300, heightDp = 300, density = 1f) {
                AnimatedContent(
                    targetState = state,
                    transitionSpec = {
                        val z = if (targetState > initialState) 1f else -1f
                        ContentTransform(
                            targetContentEnter = fadeIn(Spring(300.milliseconds)),
                            initialContentExit = fadeOut(Spring(300.milliseconds)),
                            targetContentZIndex = z,
                            sizeTransform = null,
                        )
                    },
                ) { value ->
                    Box(Modifier.size(if (value == 0) 60.dp else 90.dp, 40.dp)) {
                        Text("S$value")
                    }
                }
            }
            .use { app ->
                val container = containerOf(app)

                // Forward (0 -> 1): zIndex = +1 > 0, so S1 (90px wide) draws AFTER S0 (60px wide)
                // -> on top.
                state = 1
                flush()
                app.frame()
                val forwardSlots = contentSlotsOf(container)
                assertEquals(2, forwardSlots.size)
                assertEquals(60, forwardSlots[0].measuredWidth, "Exiting S0 should draw underneath")
                assertEquals(90, forwardSlots[1].measuredWidth, "Entering S1 should draw on top")
                app.settle()

                // Backward (1 -> 0): zIndex = -1 < +1, so S0 (60px wide) draws BEFORE S1 (90px
                // wide) -> underneath.
                state = 0
                flush()
                app.frame()
                val backwardSlots = contentSlotsOf(container)
                assertEquals(2, backwardSlots.size)
                assertEquals(
                    60,
                    backwardSlots[0].measuredWidth,
                    "Entering S0 with lower zIndex should draw underneath",
                )
                assertEquals(
                    90,
                    backwardSlots[1].measuredWidth,
                    "Exiting S1 with higher zIndex should draw on top",
                )
                app.settle()
            }
    }

    @Test
    fun interruptionRevivesExitingEntryWithStateIntactAndNoJump() {
        var tab by signal("A")
        var mountsA = 0
        var mountsB = 0
        var disposedA = 0
        var disposedB = 0
        var counterInsideA: (() -> Int)? = null
        var incrementA: (() -> Unit)? = null

        headless(widthDp = 300, heightDp = 300, density = 1f) {
                AnimatedContent(
                    targetState = tab,
                    transitionSpec = {
                        (fadeIn(Spring(350.milliseconds)) +
                            slideInHorizontally(Spring(350.milliseconds)) { it }) togetherWith
                            (fadeOut(Spring(350.milliseconds)) +
                                slideOutHorizontally(Spring(350.milliseconds)) { -it }) using
                            null
                    },
                ) { value ->
                    if (value == "A") {
                        mountsA++
                        var localCount by signal(0)
                        counterInsideA = { localCount }
                        incrementA = { localCount++ }
                        onCleanup { disposedA++ }
                        Box(Modifier.size(100.dp, 50.dp)) { Text("A:$localCount") }
                    } else {
                        mountsB++
                        onCleanup { disposedB++ }
                        Box(Modifier.size(100.dp, 50.dp)) { Text("B") }
                    }
                }
            }
            .use { app ->
                val container = containerOf(app)
                incrementA!!.invoke()
                incrementA.invoke()
                assertEquals(2, counterInsideA!!.invoke())

                // Start switching A -> B, advance a few frames so A is mid-exit.
                tab = "B"
                flush()
                app.frames(4)
                val slotsMid = contentSlotsOf(container)
                assertEquals(2, slotsMid.size)
                val slotA = slotsMid[0]
                val alphaBeforeRevive = slotA.testAlpha
                assertTrue(slotA.isInert)
                assertTrue(
                    alphaBeforeRevive in 0.05f..0.95f,
                    "A should be mid-fade, was $alphaBeforeRevive",
                )

                // Interrupt: switch back B -> A before A finishes exiting!
                tab = "A"
                flush()
                assertEquals(1, mountsA, "Reviving A must not mount a second copy")
                assertEquals(0, disposedA, "A must not have been disposed")
                assertEquals(2, counterInsideA.invoke(), "A's local state must survive revival")
                assertFalse(slotA.isInert, "Revived A must accept input again")
                // No jump: immediately after retarget, alpha starts from alphaBeforeRevive.
                assertTrue(
                    abs(slotA.testAlpha - alphaBeforeRevive) < 0.05f,
                    "Revive must not jump alpha",
                )

                app.settle()
                assertEquals(1, mountsA)
                assertEquals(1, mountsB)
                assertEquals(0, disposedA)
                assertEquals(1, disposedB)
                assertEquals(1, contentSlotsOf(container).size)
                assertEquals(1f, slotA.testAlpha, 0.005f)
                assertEquals(0f, slotA.testTx, 0.5f)
            }
    }

    @Test
    fun rapidSequenceOfChangesNeverLeavesDuplicateLiveCopies() {
        var state by signal(0)
        val liveCounts = HashMap<Int, Int>()
        var maxLiveForAnyKey = 0

        headless(widthDp = 300, heightDp = 300, density = 1f) {
                AnimatedContent(
                    targetState = state,
                    transitionSpec = {
                        (fadeIn(Spring(300.milliseconds)) +
                            slideInVertically(Spring(300.milliseconds)) { it }) togetherWith
                            (fadeOut(Spring(300.milliseconds)) +
                                slideOutVertically(Spring(300.milliseconds)) { -it }) using
                            SizeTransform()
                    },
                ) { value ->
                    val count = (liveCounts[value] ?: 0) + 1
                    liveCounts[value] = count
                    if (count > maxLiveForAnyKey) maxLiveForAnyKey = count
                    onCleanup {
                        val left = (liveCounts[value] ?: 1) - 1
                        if (left == 0) liveCounts.remove(value) else liveCounts[value] = left
                    }
                    Box(Modifier.size((60 + value * 20).dp, (40 + value * 15).dp)) {
                        Text("State $value")
                    }
                }
            }
            .use { app ->
                val sequence = listOf(1, 2, 1, 0, 3, 2, 0, 1, 3, 1)
                for (next in sequence) {
                    state = next
                    flush()
                    app.frames(2)
                    for ((k, c) in liveCounts) {
                        assertTrue(c <= 1, "Key $k had $c live copies during rapid sequence")
                    }
                }

                assertEquals(1, maxLiveForAnyKey, "Never more than one live copy of any state key")

                app.settle()
                assertEquals(
                    mapOf(1 to 1),
                    liveCounts,
                    "Only the final state (1) should remain mounted",
                )
                val container = containerOf(app)
                assertEquals(80, container.measuredWidth)
                assertEquals(55, container.measuredHeight)
                assertEquals(1, contentSlotsOf(container).size)
            }
    }

    @Test
    fun contentKeyGroupsStatesWithoutTransitionOrRemount() {
        data class UiState(val group: String, val revision: Int)

        var state by signal(UiState("alpha", 1))
        var mounts = 0

        headless(widthDp = 300, heightDp = 300, density = 1f) {
                AnimatedContent(
                    targetState = state,
                    contentKey = { it.group },
                ) { value ->
                    mounts++
                    Box(Modifier.size(100.dp, 40.dp)) { Text("${value.group}-${value.revision}") }
                }
            }
            .use { app ->
                assertEquals(1, mounts)
                state = UiState("alpha", 2)
                flush()
                app.frame()
                assertEquals(1, mounts, "Same contentKey must not remount or transition")

                state = UiState("beta", 1)
                flush()
                app.settle()
                assertEquals(2, mounts, "Different contentKey must mount the new state")
            }
    }

    @Test
    fun crossfadeFadesBetweenStatesWithoutSizeAnimation() {
        var state by signal("first")
        var firstDisposed = false

        headless(widthDp = 300, heightDp = 300, density = 1f) {
                Crossfade(targetState = state, spring = Spring(250.milliseconds)) { value ->
                    if (value == "first") {
                        onCleanup { firstDisposed = true }
                        Box(Modifier.size(80.dp, 40.dp)) { Text("First") }
                    } else {
                        Box(Modifier.size(160.dp, 90.dp)) { Text("Second") }
                    }
                }
            }
            .use { app ->
                val container = containerOf(app)
                assertEquals(80, container.measuredWidth)
                assertEquals(40, container.measuredHeight)

                state = "second"
                flush()
                app.frame()

                // Crossfade uses sizeTransform = null -> jumps directly to target size while fading
                // alpha.
                assertEquals(160, container.measuredWidth)
                assertEquals(90, container.measuredHeight)
                val slots = contentSlotsOf(container)
                assertEquals(2, slots.size)
                assertTrue(slots[0].isInert)
                assertTrue(slots[0].testAlpha in 0.01f..0.99f)
                assertTrue(slots[1].testAlpha in 0.01f..0.99f)

                app.settle()
                assertTrue(firstDisposed)
                assertEquals(1, contentSlotsOf(container).size)
                assertEquals(1f, contentSlotsOf(container)[0].testAlpha, 0.005f)
            }
    }

    @Test
    fun blurReplaceTakesOneOutOfFocusAndBringsTheOtherIn() {
        var state by signal(false)
        headless(widthDp = 300, heightDp = 300, density = 2f) {
                AnimatedContent(state, transitionSpec = { blurReplace(radius = 8.dp) }) { now ->
                    Box(Modifier.size(if (now) 40.dp else 80.dp)) {}
                }
            }
            .use { app ->
                app.settle()
                val container = containerOf(app)
                fun blurs() = contentSlotsOf(container).map { it.extOrNull?.layerBlurRadiusPx ?: 0f }
                assertEquals(listOf(0f), blurs())
                state = true
                repeat(4) { app.frame(dtMillis = 16L) }
                val (out, into) = blurs()
                assertTrue(out in 0.5f..15.5f, "leaving: $out of 16 px")
                assertTrue(into in 0.5f..15.5f, "arriving: $into of 16 px")
                val before = out
                app.frame(dtMillis = 16L)
                assertTrue(blurs()[0] > before && blurs()[1] < into)

                // Turned around halfway, the first one comes back from where it is.
                val halfway = blurs()[0]
                state = false
                app.frame(dtMillis = 16L)
                assertTrue(blurs().any { abs(it - halfway) < 5f })
                app.settle()
                assertEquals(listOf(0f), blurs())
                assertEquals(1, contentSlotsOf(container).size)
            }
    }
}
