package crow.ui

import android.util.DisplayMetrics
import androidx.test.core.app.ApplicationProvider
import crow.motion.FrameClock
import crow.motion.Motion
import crow.runtime.BackEvent
import crow.runtime.BackStack
import crow.runtime.NavHost
import crow.runtime.NavTransition
import crow.runtime.ScreenChange
import crow.runtime.Ui
import crow.signals.flush
import crow.ui.node.CrowView
import crow.ui.node.LNode
import crow.ui.node.measure
import crow.ui.node.place
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Unit tests for [SharedAxisTransition], [FadeThroughTransition], [FadeTransition],
 * [SlideOverTransition], and [ScaleTransition]:
 * - start, mid-flight, and settled poses for every [ScreenChange]
 * - Material fade-through threshold (0.35), distances (30 dp), and scale factors
 * - predictive back [NavTransition.seek] followed by commit and cancel (including velocity handoff)
 * - mid-flight reversal and modal routes
 * - `Modifier.sharedElement` flight in every pattern
 */
@RunWith(RobolectricTestRunner::class)
class TransitionsTest {
    private var previousClock: FrameClock? = null
    private var previousTimeScale: Float = 1f
    private val clock = ManualClock()

    @Before
    fun installClock() {
        previousClock = Motion.clock
        previousTimeScale = Motion.timeScale
        Motion.clock = clock
        Motion.timeScale = 1f
    }

    @After
    fun restoreClock() {
        Motion.clock = previousClock
        Motion.timeScale = previousTimeScale
    }

    private class ManualClock : FrameClock {
        private var pending: ((Long) -> Unit)? = null
        private var nowNanos = 1_000_000_000L

        override fun requestFrame(onFrame: (Long) -> Unit) {
            pending = onFrame
        }

        fun step(millis: Long = 16L): Boolean {
            val cb = pending ?: return false
            pending = null
            nowNanos += millis * 1_000_000L
            cb(nowNanos)
            return true
        }

        fun settle(maxFrames: Int = 200): Int {
            var count = 0
            while (count < maxFrames && step()) count++
            return count
        }
    }

    private fun testEnv(widthPx: Int = 400, density: Float = 2f): UiEnv {
        val metrics =
            DisplayMetrics().apply {
                this.widthPixels = widthPx
                this.heightPixels = 800
                this.density = density
            }
        return UiEnv(metrics, ApplicationProvider.getApplicationContext())
    }

    private fun makeRegion(env: UiEnv): Pair<NodeRegion, LNode> {
        val parent = LNode(LNode.BOX)
        val scope = UiNodeScope(parent, env, null, null, 0)
        val region = scope.openRegion() as NodeRegion
        val box =
            LNode(LNode.BOX).apply {
                width = env.widthPx
                height = 800
            }
        attach(region.scope as UiNodeScope, box)
        parent.measure(env.widthPx, 800)
        parent.place()
        return region to box
    }

    private fun assertApprox(expected: Float, actual: Float, tol: Float = 0.01f, msg: String = "") {
        assertTrue(
            abs(expected - actual) <= tol,
            "$msg expected=$expected actual=$actual (tol=$tol)",
        )
    }

    private fun assertIdentity(node: LNode, msg: String = "") {
        val props = node.layerProperties()
        assertApprox(1f, props[0], 0.002f, "$msg alpha")
        assertApprox(0f, props[1], 0.5f, "$msg tx")
        assertApprox(0f, props[2], 0.5f, "$msg ty")
        assertApprox(1f, props[3], 0.002f, "$msg scaleX")
        assertApprox(1f, props[4], 0.002f, "$msg scaleY")
    }

    private fun allPatterns(): List<Pair<String, () -> NavTransition>> =
        listOf(
            "SharedAxis(X)" to { SharedAxisTransition(SharedAxis.X) },
            "SharedAxis(Y)" to { SharedAxisTransition(SharedAxis.Y) },
            "SharedAxis(Z)" to { SharedAxisTransition(SharedAxis.Z) },
            "FadeThrough" to { FadeThroughTransition() },
            "Fade" to { FadeTransition() },
            "SlideOver" to { SlideOverTransition() },
            "Scale" to { ScaleTransition() },
        )

    // --- SharedAxisTransition (X, Y, Z) ----------------------------------------------------------

    @Test
    fun sharedAxisXStartThresholdAndSettledPoses() {
        val env = testEnv(widthPx = 400, density = 2f) // 30 dp = 60 px
        val transition = SharedAxisTransition(SharedAxis.X)
        val (enterRegion, enterNode) = makeRegion(env)
        val (coverRegion, coverNode) = makeRegion(env)

        var coverDone = 0
        var enterDone = 0
        transition.animate(coverRegion, ScreenChange.Cover, modal = false) { coverDone++ }
        transition.animate(enterRegion, ScreenChange.Enter, modal = false) { enterDone++ }

        // Start poses immediately after animate(): Enter at (+60px, alpha=0), Cover at (0px,
        // alpha=1).
        val enterStart = enterNode.layerProperties()
        assertApprox(0f, enterStart[0], msg = "Enter start alpha")
        assertApprox(60f, enterStart[1], msg = "Enter start tx")
        val coverStart = coverNode.layerProperties()
        assertApprox(1f, coverStart[0], msg = "Cover start alpha")
        assertApprox(0f, coverStart[1], msg = "Cover start tx")

        clock.settle()
        assertEquals(1, coverDone)
        assertEquals(1, enterDone)
        assertIdentity(enterNode, "Enter settled")
        val coverEnd = coverNode.layerProperties()
        assertApprox(0f, coverEnd[0], msg = "Cover end alpha")
        assertApprox(-60f, coverEnd[1], msg = "Cover end tx")
        assertNull(enterRegion.motion)
        assertNull(coverRegion.motion)
    }

    @Test
    fun sharedAxisYMovesVerticallyBy30Dp() {
        val env = testEnv(widthPx = 400, density = 3f) // 30 dp = 90 px
        val transition = SharedAxisTransition(SharedAxis.Y)
        val (enterRegion, enterNode) = makeRegion(env)
        val (coverRegion, coverNode) = makeRegion(env)

        transition.animate(coverRegion, ScreenChange.Cover, modal = false) {}
        transition.animate(enterRegion, ScreenChange.Enter, modal = false) {}

        val enterStart = enterNode.layerProperties()
        assertApprox(0f, enterStart[0], msg = "Y Enter start alpha")
        assertApprox(0f, enterStart[1], msg = "Y Enter start tx")
        assertApprox(90f, enterStart[2], msg = "Y Enter start ty")

        clock.settle()
        assertIdentity(enterNode, "Y Enter settled")
        val coverEnd = coverNode.layerProperties()
        assertApprox(0f, coverEnd[0], msg = "Y Cover end alpha")
        assertApprox(-90f, coverEnd[2], msg = "Y Cover end ty")
    }

    @Test
    fun sharedAxisZScales08To10And10To11() {
        val env = testEnv()
        val transition = SharedAxisTransition(SharedAxis.Z)
        val (enterRegion, enterNode) = makeRegion(env)
        val (coverRegion, coverNode) = makeRegion(env)

        transition.animate(coverRegion, ScreenChange.Cover, modal = false) {}
        transition.animate(enterRegion, ScreenChange.Enter, modal = false) {}

        // Push: Enter starts at 0.8x (alpha 0), Cover starts at 1.0x (alpha 1).
        val enterStart = enterNode.layerProperties()
        assertApprox(0f, enterStart[0], msg = "Z Enter start alpha")
        assertApprox(0.8f, enterStart[3], msg = "Z Enter start scaleX")
        assertApprox(0.8f, enterStart[4], msg = "Z Enter start scaleY")

        clock.settle()
        assertIdentity(enterNode, "Z Enter settled")
        val coverEnd = coverNode.layerProperties()
        assertApprox(0f, coverEnd[0], msg = "Z Cover end alpha")
        assertApprox(1.1f, coverEnd[3], msg = "Z Cover end scaleX")
        assertApprox(1.1f, coverEnd[4], msg = "Z Cover end scaleY")

        // Pop: Exit shrinks 1.0 -> 0.8, Reveal shrinks 1.1 -> 1.0.
        transition.animate(enterRegion, ScreenChange.Exit, modal = false) {}
        transition.animate(coverRegion, ScreenChange.Reveal, modal = false) {}

        val revealStart = coverNode.layerProperties()
        assertApprox(0f, revealStart[0], msg = "Z Reveal start alpha")
        assertApprox(1.1f, revealStart[3], msg = "Z Reveal start scaleX")

        clock.settle()
        assertIdentity(coverNode, "Z Reveal settled")
        val exitEnd = enterNode.layerProperties()
        assertApprox(0f, exitEnd[0], msg = "Z Exit end alpha")
        assertApprox(0.8f, exitEnd[3], msg = "Z Exit end scaleX")
    }

    @Test
    fun sharedAxisFadeThroughThresholdAt35Percent() {
        val env = testEnv(widthPx = 400, density = 2f)
        val transition = SharedAxisTransition(SharedAxis.X)
        val (topRegion, topNode) = makeRegion(env)
        val (belowRegion, belowNode) = makeRegion(env)

        // At fraction = 0.175 (half of 0.35): outgoing is at alpha 0.5, incoming still 0.
        transition.seek(topRegion, ScreenChange.Exit, modal = false, event = BackEvent(0.175f))
        transition.seek(belowRegion, ScreenChange.Reveal, modal = false, event = BackEvent(0.175f))
        assertApprox(0.5f, topNode.layerProperties()[0], msg = "Exit alpha at 17.5%")
        assertApprox(0f, belowNode.layerProperties()[0], msg = "Reveal alpha at 17.5%")

        // At fraction = 0.35: outgoing just reached 0, incoming is at threshold (still 0).
        transition.seek(topRegion, ScreenChange.Exit, modal = false, event = BackEvent(0.35f))
        transition.seek(belowRegion, ScreenChange.Reveal, modal = false, event = BackEvent(0.35f))
        assertApprox(0f, topNode.layerProperties()[0], msg = "Exit alpha at 35%")
        assertApprox(0f, belowNode.layerProperties()[0], msg = "Reveal alpha at 35%")

        // At fraction = 0.675 (halfway through remaining 65%): outgoing stays 0, incoming is at
        // 0.5.
        transition.seek(topRegion, ScreenChange.Exit, modal = false, event = BackEvent(0.675f))
        transition.seek(belowRegion, ScreenChange.Reveal, modal = false, event = BackEvent(0.675f))
        assertApprox(0f, topNode.layerProperties()[0], msg = "Exit alpha at 67.5%")
        assertApprox(0.5f, belowNode.layerProperties()[0], msg = "Reveal alpha at 67.5%")
    }

    // --- FadeThroughTransition -------------------------------------------------------------------

    @Test
    fun fadeThroughScalesIncomingFrom092AndKeepsOutgoingAt1() {
        val env = testEnv()
        val transition = FadeThroughTransition()
        val (enterRegion, enterNode) = makeRegion(env)
        val (coverRegion, coverNode) = makeRegion(env)

        transition.animate(coverRegion, ScreenChange.Cover, modal = false) {}
        transition.animate(enterRegion, ScreenChange.Enter, modal = false) {}

        val enterStart = enterNode.layerProperties()
        assertApprox(0f, enterStart[0], msg = "FadeThrough Enter start alpha")
        assertApprox(0.92f, enterStart[3], msg = "FadeThrough Enter start scale")

        clock.settle()
        assertIdentity(enterNode, "FadeThrough Enter settled")
        val coverEnd = coverNode.layerProperties()
        assertApprox(0f, coverEnd[0], msg = "FadeThrough Cover end alpha")
        assertApprox(1f, coverEnd[3], msg = "FadeThrough Cover stays at scale 1.0")
    }

    // --- FadeTransition --------------------------------------------------------------------------

    @Test
    fun fadeTransitionCrossfadesWithNoTranslationOrScale() {
        val env = testEnv()
        val transition = FadeTransition()
        val (enterRegion, enterNode) = makeRegion(env)
        val (coverRegion, coverNode) = makeRegion(env)

        transition.animate(coverRegion, ScreenChange.Cover, modal = false) {}
        transition.animate(enterRegion, ScreenChange.Enter, modal = false) {}

        val enterStart = enterNode.layerProperties()
        assertApprox(0f, enterStart[0], msg = "Fade Enter start alpha")
        assertApprox(0f, enterStart[1], msg = "Fade Enter tx")
        assertApprox(0f, enterStart[2], msg = "Fade Enter ty")
        assertApprox(1f, enterStart[3], msg = "Fade Enter scaleX")

        clock.step()
        val enterMid = enterNode.layerProperties()
        assertTrue(enterMid[0] in 0.01f..0.99f, "Expected mid-fade alpha, was ${enterMid[0]}")
        assertApprox(0f, enterMid[1])
        assertApprox(1f, enterMid[3])

        clock.settle()
        assertIdentity(enterNode, "Fade Enter settled")
        assertApprox(0f, coverNode.layerProperties()[0], msg = "Fade Cover end alpha")
        assertApprox(1f, coverNode.layerProperties()[3], msg = "Fade Cover end scale")
    }

    // --- SlideOverTransition ---------------------------------------------------------------------

    @Test
    fun slideOverSlidesNewScreenFullWidthAndDimsDriftsOld() {
        val env = testEnv(widthPx = 400, density = 2f)
        val transition = SlideOverTransition()
        val (enterRegion, enterNode) = makeRegion(env)
        val (coverRegion, coverNode) = makeRegion(env)

        transition.animate(coverRegion, ScreenChange.Cover, modal = false) {}
        transition.animate(enterRegion, ScreenChange.Enter, modal = false) {}

        // Entering screen starts at +width with full opacity.
        val enterStart = enterNode.layerProperties()
        assertApprox(1f, enterStart[0], msg = "SlideOver Enter start alpha")
        assertApprox(400f, enterStart[1], msg = "SlideOver Enter start tx")

        clock.settle()
        assertIdentity(enterNode, "SlideOver Enter settled")
        // Covered screen drifted -30% (-120px) and dimmed by 0.30 (alpha = 0.70).
        val coverEnd = coverNode.layerProperties()
        assertApprox(0.70f, coverEnd[0], msg = "SlideOver Cover end alpha")
        assertApprox(-120f, coverEnd[1], msg = "SlideOver Cover end tx")
    }

    // --- ScaleTransition -------------------------------------------------------------------------

    @Test
    fun scaleTransitionScalesAndFadesBothScreens() {
        val env = testEnv()
        val transition = ScaleTransition()
        val (enterRegion, enterNode) = makeRegion(env)
        val (coverRegion, coverNode) = makeRegion(env)

        transition.animate(coverRegion, ScreenChange.Cover, modal = false) {}
        transition.animate(enterRegion, ScreenChange.Enter, modal = false) {}

        val enterStart = enterNode.layerProperties()
        assertApprox(0f, enterStart[0], msg = "Scale Enter start alpha")
        assertApprox(0.92f, enterStart[3], msg = "Scale Enter start scale")

        clock.settle()
        assertIdentity(enterNode, "Scale Enter settled")
        val coverEnd = coverNode.layerProperties()
        assertApprox(0f, coverEnd[0], msg = "Scale Cover end alpha")
        assertApprox(0.96f, coverEnd[3], msg = "Scale Cover end scale")
    }

    // --- Predictive back: seek -> commit & seek -> cancel across ALL patterns --------------------

    @Test
    fun everyPatternSeeksCommitsAndCancelsExactly() {
        for ((name, factory) in allPatterns()) {
            val env = testEnv(widthPx = 400, density = 2f)

            // 1. Seek -> Commit
            run {
                val transition = factory()
                val (topRegion, topNode) = makeRegion(env)
                val (belowRegion, belowNode) = makeRegion(env)

                transition.seek(
                    topRegion,
                    ScreenChange.Exit,
                    modal = false,
                    event = BackEvent(0.2f),
                )
                transition.seek(
                    belowRegion,
                    ScreenChange.Reveal,
                    modal = false,
                    event = BackEvent(0.2f),
                )
                Thread.sleep(2)
                transition.seek(
                    topRegion,
                    ScreenChange.Exit,
                    modal = false,
                    event = BackEvent(0.5f),
                )
                transition.seek(
                    belowRegion,
                    ScreenChange.Reveal,
                    modal = false,
                    event = BackEvent(0.5f),
                )
                flush()

                var topDone = 0
                var belowDone = 0
                transition.animate(topRegion, ScreenChange.Exit, modal = false) { topDone++ }
                transition.animate(belowRegion, ScreenChange.Reveal, modal = false) { belowDone++ }

                val frames = clock.settle()
                assertTrue(frames > 0, "$name commit should animate")
                assertEquals(1, topDone, "$name commit topDone")
                assertEquals(1, belowDone, "$name commit belowDone")
                assertIdentity(belowNode, "$name commit revealed")
                assertNull(topRegion.motion, "$name commit topRegion.motion cleared")
                assertNull(belowRegion.motion, "$name commit belowRegion.motion cleared")
            }

            // 2. Seek -> Cancel (must land cleanly back at rest with zero jump)
            run {
                val transition = factory()
                val (topRegion, topNode) = makeRegion(env)
                val (belowRegion, belowNode) = makeRegion(env)

                transition.seek(
                    topRegion,
                    ScreenChange.Exit,
                    modal = false,
                    event = BackEvent(0.3f),
                )
                transition.seek(
                    belowRegion,
                    ScreenChange.Reveal,
                    modal = false,
                    event = BackEvent(0.3f),
                )
                flush()
                val alphaBeforeCancel = topNode.layerProperties()[0]

                var topDone = 0
                var belowDone = 0
                transition.animate(topRegion, ScreenChange.Enter, modal = false) { topDone++ }
                transition.animate(belowRegion, ScreenChange.Cover, modal = false) { belowDone++ }
                flush()

                // No discontinuous jump when cancelling across asymmetric fade thresholds.
                assertApprox(
                    alphaBeforeCancel,
                    topNode.layerProperties()[0],
                    0.01f,
                    "$name cancel alpha continuity",
                )

                val frames = clock.settle()
                assertTrue(frames > 0, "$name cancel should animate")
                assertEquals(1, topDone, "$name cancel topDone")
                assertEquals(1, belowDone, "$name cancel belowDone")
                assertIdentity(topNode, "$name cancel top restored")
                assertNull(topRegion.motion, "$name cancel topRegion.motion cleared")
                assertNull(belowRegion.motion, "$name cancel belowRegion.motion cleared")
            }
        }
    }

    @Test
    fun seekHandsGestureVelocityIntoCommitSpring() {
        val env = testEnv(widthPx = 400, density = 2f)

        // Compare first frame of commit after a fast swipe vs starting from rest at the same
        // position.
        val restTransition = SlideOverTransition()
        val (restRegion, restNode) = makeRegion(env)
        restTransition.seek(restRegion, ScreenChange.Exit, modal = false, event = BackEvent(0.4f))
        // Single sample -> velocity = 0
        restTransition.animate(restRegion, ScreenChange.Exit, modal = false) {}
        clock.step(16L)
        val restFirstTx = restNode.layerProperties()[1]
        clock.settle()

        val fastTransition = SlideOverTransition()
        val (fastRegion, fastNode) = makeRegion(env)
        fastTransition.seek(fastRegion, ScreenChange.Exit, modal = false, event = BackEvent(0.1f))
        Thread.sleep(5)
        fastTransition.seek(fastRegion, ScreenChange.Exit, modal = false, event = BackEvent(0.4f))
        fastTransition.animate(fastRegion, ScreenChange.Exit, modal = false) {}
        clock.step(16L)
        val fastFirstTx = fastNode.layerProperties()[1]
        clock.settle()

        assertTrue(
            fastFirstTx > restFirstTx,
            "Expected fast swipe velocity handoff to advance further on first frame: fast=$fastFirstTx rest=$restFirstTx",
        )
    }

    // --- Mid-flight reversal & Modal routes ------------------------------------------------------

    @Test
    fun midFlightReversalSupersedesPreviousCallbackOnceAndSettles() {
        val env = testEnv()
        val transition = SharedAxisTransition(SharedAxis.Z)
        val (enterRegion, enterNode) = makeRegion(env)
        val (coverRegion, coverNode) = makeRegion(env)

        var firstEnterDone = 0
        var secondExitDone = 0
        transition.animate(coverRegion, ScreenChange.Cover, modal = false) {}
        transition.animate(enterRegion, ScreenChange.Enter, modal = false) { firstEnterDone++ }
        clock.step(16L)
        clock.step(16L)

        // Reverse mid-flight.
        transition.animate(enterRegion, ScreenChange.Exit, modal = false) { secondExitDone++ }
        transition.animate(coverRegion, ScreenChange.Reveal, modal = false) {}
        assertEquals(1, firstEnterDone, "Superseded animation must call done immediately")
        assertEquals(0, secondExitDone)

        clock.settle()
        assertEquals(1, firstEnterDone)
        assertEquals(1, secondExitDone)
        assertIdentity(coverNode, "Reversed reveal settled")
        assertApprox(0f, enterNode.layerProperties()[0], msg = "Reversed exit settled")
    }

    @Test
    fun modalRouteLeavesUnderlyingScreenUntouched() {
        for ((name, factory) in allPatterns()) {
            val env = testEnv()
            val transition = factory()
            val (belowRegion, belowNode) = makeRegion(env)
            val (modalRegion, modalNode) = makeRegion(env)

            var belowDone = 0
            transition.animate(belowRegion, ScreenChange.Cover, modal = true) { belowDone++ }
            assertEquals(1, belowDone, "$name modal cover should complete synchronously")
            assertIdentity(belowNode, "$name screen below modal stays at rest")

            var modalDone = 0
            transition.animate(modalRegion, ScreenChange.Enter, modal = true) { modalDone++ }
            assertApprox(0f, modalNode.layerProperties()[0], msg = "$name modal start alpha")
            clock.settle()
            assertEquals(1, modalDone, "$name modal enter done")
            assertIdentity(modalNode, "$name modal enter settled")
        }
    }

    // --- Shared elements fly in ALL patterns -----------------------------------------------------

    @Test
    fun sharedElementsFlyInEveryPattern() {
        for ((name, factory) in allPatterns()) {
            val host = CrowView(ApplicationProvider.getApplicationContext())
            val stack = BackStack<Int>(0)
            val transition = factory()

            host.setContent {
                SharedElementNavTestRoot(stack, transition)
            }
            host.measure(
                android.view.View.MeasureSpec.makeMeasureSpec(
                    400,
                    android.view.View.MeasureSpec.EXACTLY,
                ),
                android.view.View.MeasureSpec.makeMeasureSpec(
                    800,
                    android.view.View.MeasureSpec.EXACTLY,
                ),
            )
            host.layout(0, 0, 400, 800)
            flush()
            assertTrue(host.overlays.isEmpty(), "$name no overlay before push")

            // Push screen 1: shared element "hero" must launch a flight overlay.
            stack.push(1)
            flush()
            host.measure(
                android.view.View.MeasureSpec.makeMeasureSpec(
                    400,
                    android.view.View.MeasureSpec.EXACTLY,
                ),
                android.view.View.MeasureSpec.makeMeasureSpec(
                    800,
                    android.view.View.MeasureSpec.EXACTLY,
                ),
            )
            host.layout(0, 0, 400, 800)
            assertFalse(
                host.overlays.isEmpty(),
                "$name expected shared element flight overlay on push",
            )

            // Settle: flight lands and removes its overlay.
            clock.settle()
            assertTrue(
                host.overlays.isEmpty(),
                "$name expected flight overlay removed after settle",
            )

            // Pop back to screen 0: shared element flies back.
            stack.pop()
            flush()
            assertFalse(
                host.overlays.isEmpty(),
                "$name expected shared element flight overlay on pop",
            )
            clock.settle()
            assertTrue(
                host.overlays.isEmpty(),
                "$name expected flight overlay removed after pop settle",
            )
        }
    }

    @Test
    fun reducedMotionTimeScaleZeroSettlesSynchronously() {
        Motion.timeScale = 0f
        for ((name, factory) in allPatterns()) {
            val env = testEnv()
            val transition = factory()
            val (region, node) = makeRegion(env)
            var done = 0
            transition.animate(region, ScreenChange.Enter, modal = false) { done++ }
            assertEquals(1, done, "$name should settle synchronously when timeScale = 0")
            assertIdentity(node, "$name reduced motion settled")
        }
    }
}

@Ui
private fun SharedElementNavTestRoot(
    @crow.runtime.Once stack: BackStack<Int>,
    @crow.runtime.Once transition: NavTransition,
) {
    Box(Modifier.fillMaxSize()) {
        NavHost(stack, transition = transition) { screen ->
            if (screen == 0) {
                Box(Modifier.fillMaxSize()) {
                    Box(
                        Modifier.size(40.dp).sharedElement("hero").background(0xFF6750A4.toInt())
                    ) {}
                }
            } else {
                Box(Modifier.fillMaxSize().padding(all = 80.dp)) {
                    Box(
                        Modifier.size(120.dp).sharedElement("hero").background(0xFF6750A4.toInt())
                    ) {}
                }
            }
        }
    }
}
