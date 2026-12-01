package crow.ui.node

import crow.motion.Motion
import crow.signals.Owner
import crow.signals.Read
import crow.signals.currentOwner
import crow.signals.signal
import crow.ui.Box
import crow.ui.Modifier
import crow.ui.dp
import crow.ui.graphicsLayer
import crow.ui.loopingPhase
import crow.ui.size
import crow.ui.test.headless
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class LoopingPhaseTest {

    @Test
    fun advancesLinearlyAndWrapsEachPeriod() {
        lateinit var phase: Read<Float>
        headless(widthDp = 120, heightDp = 120, density = 1f) {
                phase = loopingPhase(period = 200.milliseconds, reducedMotionPhase = 0.4f)
                Box(Modifier.size(40.dp).graphicsLayer { alpha = phase.value })
            }
            .use { app ->
                var wraps = 0
                var sawMid = false
                var last = phase.peek()
                repeat(30) {
                    app.frame(dtMillis = 16L)
                    val v = phase.peek()
                    assertTrue(v in 0f..1f, "phase out of range: $v")
                    if (v in 0.25f..0.75f) sawMid = true
                    if (v < last - 0.5f) wraps++
                    last = v
                }
                assertTrue(sawMid, "loopingPhase should traverse the middle of the cycle")
                assertTrue(
                    wraps >= 2,
                    "expected >= 2 wraps over 480ms with 200ms period, got $wraps",
                )
            }
    }

    @Test
    fun pausesWhenOwnerIsInactiveAndResumesFromPausedPhase() {
        lateinit var phase: Read<Float>
        lateinit var innerOwner: Owner
        val show = signal(true)
        headless(widthDp = 120, heightDp = 120, density = 1f) {
                if (show.value) {
                    innerOwner = currentOwner()!!
                    phase = loopingPhase(period = 1000.milliseconds, reducedMotionPhase = 0.35f)
                    Box(Modifier.size(40.dp).graphicsLayer { alpha = phase.value })
                }
            }
            .use { app ->
                repeat(10) { app.frame(dtMillis = 20L) }
                val pausedAt = phase.peek()
                assertTrue(pausedAt > 0.1f, "expected phase to advance before pause, got $pausedAt")

                innerOwner.setActive(false)
                app.frame(dtMillis = 0L) // flush deactivation before draining already-queued frame
                app.frame(dtMillis = 16L)
                assertFalse(app.hasPendingWork(), "inactive owner must stop scheduling frames")
                repeat(10) { app.frame(dtMillis = 20L) }
                assertEquals(
                    pausedAt,
                    phase.peek(),
                    1e-4f,
                    "paused phase must stay frozen while inactive",
                )

                innerOwner.setActive(true)
                app.frame(dtMillis = 0L)
                assertTrue(app.hasPendingWork(), "reactivated owner must resume scheduling frames")
                app.frame(dtMillis = 20L)
                val resumed = phase.peek()
                assertTrue(
                    resumed > pausedAt,
                    "resumed phase ($resumed) must advance past paused value ($pausedAt)",
                )
                assertTrue(
                    resumed - pausedAt < 0.1f,
                    "resumed phase must not jump by paused wall time (delta=${resumed - pausedAt})",
                )
            }
    }

    @Test
    fun holdsReducedMotionPhaseOnLiveToggleAndTimeScaleZero() {
        lateinit var phase: Read<Float>
        headless(widthDp = 120, heightDp = 120, density = 1f) {
                phase = loopingPhase(period = 1000.milliseconds, reducedMotionPhase = 0.35f)
                Box(Modifier.size(40.dp).graphicsLayer { alpha = phase.value })
            }
            .use { app ->
                repeat(5) { app.frame(dtMillis = 20L) }
                assertTrue(phase.peek() > 0f && phase.peek() != 0.35f)

                // Live reduced motion via host config.
                app.setReducedMotion(true)
                assertEquals(
                    0.35f,
                    phase.peek(),
                    1e-5f,
                    "reducedMotion=true must snap to reducedMotionPhase",
                )
                app.frame(dtMillis = 16L)
                assertFalse(app.hasPendingWork(), "reducedMotion=true must stop scheduling frames")
                repeat(5) { app.frame(dtMillis = 20L) }
                assertEquals(0.35f, phase.peek(), 1e-5f)

                // Live resume.
                app.setReducedMotion(false)
                assertTrue(
                    app.hasPendingWork(),
                    "reducedMotion=false must resume scheduling frames",
                )
                repeat(5) { app.frame(dtMillis = 20L) }
                assertTrue(phase.peek() > 0.35f, "phase must advance after reducedMotion turns off")

                // Mid-flight Motion.timeScale = 0f.
                Motion.timeScale = 0f
                app.frame(dtMillis = 16L)
                assertEquals(
                    0.35f,
                    phase.peek(),
                    1e-5f,
                    "Motion.timeScale<=0 must hold reducedMotionPhase",
                )
                assertFalse(app.hasPendingWork(), "Motion.timeScale<=0 must stop scheduling frames")
            }
    }

    @Test
    fun stopsSchedulingFramesOnCleanup() {
        val show = signal(true)
        lateinit var phase: Read<Float>
        headless(widthDp = 120, heightDp = 120, density = 1f) {
                if (show.value) {
                    phase = loopingPhase(period = 500.milliseconds, reducedMotionPhase = 0.5f)
                    Box(Modifier.size(40.dp).graphicsLayer { alpha = phase.value })
                }
            }
            .use { app ->
                repeat(5) { app.frame(dtMillis = 16L) }
                assertTrue(app.hasPendingWork())

                show.value = false
                app.frame(dtMillis = 0L) // flush unmount before draining already-queued frame
                val frozen = phase.peek()
                app.frame(dtMillis = 16L)
                assertFalse(
                    app.hasPendingWork(),
                    "unmounted loopingPhase must stop scheduling frames",
                )
                repeat(10) { app.frame(dtMillis = 16L) }
                assertEquals(
                    frozen,
                    phase.peek(),
                    1e-5f,
                    "unmounted loopingPhase must stop advancing",
                )
            }
    }

    @Test
    fun tickingAllocatesWithinBudgetPerFrame() {
        val baseline =
            (1..3).minOf {
                PerfGuardHelpers.measureBaselineRedrawFrameBytes(
                    widthDp = 120,
                    heightDp = 120,
                    density = 1f,
                    warmup = 30,
                    samples = 60,
                )
            }
        var totalPerFrame = 0L
        var active = false
        headless(widthDp = 120, heightDp = 120, density = 1f) {
                val phase = loopingPhase(period = 1000.milliseconds)
                Box(Modifier.size(40.dp).graphicsLayer { alpha = 0.5f + 0.5f * phase.value })
            }
            .use { app ->
                repeat(60) { app.frame() }
                totalPerFrame =
                    (1..3).minOf {
                        val before = PerfGuardHelpers.allocatedBytes()
                        repeat(60) { app.frame() }
                        (PerfGuardHelpers.allocatedBytes() - before) / 60
                    }
                active = app.hasPendingWork()
            }
        val net = totalPerFrame - baseline
        println(
            "UI_PERF_GUARD loopingPhase: total=$totalPerFrame B, baseline=$baseline B, net=$net B"
        )
        assertTrue(active, "loopingPhase must remain active during measurement")
        // One boxed Float signal write + TestFrameClock tick + single RenderNode layer update.
        assertTrue(
            net <= 512L,
            "loopingPhase allocated $net B/frame net (total=$totalPerFrame, baseline=$baseline, budget=512)",
        )
    }
}
