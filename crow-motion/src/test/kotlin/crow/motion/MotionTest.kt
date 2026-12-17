package crow.motion

import crow.signals.SignalInspection
import crow.signals.currentOwner
import crow.signals.flush
import crow.signals.isTransitionPending
import crow.signals.renderEffect
import crow.signals.resource
import crow.signals.root
import crow.signals.signal
import crow.signals.subscriberCount
import kotlin.math.abs
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CompletableDeferred

/** A frame clock stepped by hand at 60 fps. */
private class TestClock : FrameClock {
    private var pending: ((Long) -> Unit)? = null
    var now = 0L

    override fun requestFrame(onFrame: (frameTimeNanos: Long) -> Unit) {
        pending = onFrame
    }

    /** Runs [count] frames (each only if one was requested). */
    fun frames(count: Int = 1) {
        repeat(count) {
            now += 16_666_667
            val f = pending ?: return
            pending = null
            f(now)
        }
    }

    val hasFrameRequested: Boolean
        get() = pending != null
}

class MotionTest {
    private lateinit var clock: TestClock

    @BeforeTest
    fun setUp() {
        Driver.reset()
        clock = TestClock()
        Motion.clock = clock
        Motion.timeScale = 1f
    }

    @AfterTest
    fun tearDown() {
        Driver.reset()
        Motion.clock = null
        Motion.timeScale = 1f
    }

    @Test
    fun callbacksCanCancelAndRestartLaterSpringsWithoutSteppingThemTwice() {
        val random = kotlin.random.Random(17)
        val fast = Spring(1.milliseconds)
        repeat(32) {
            val group = List(48) { Animatable(0f) }
            val action = List(group.size) { random.nextInt(3) }
            val completed = mutableListOf<Int>()
            Animatable(0f).animateTo(1f, fast) {
                for (i in group.indices.shuffled(random)) {
                    if (action[i] == 0) continue
                    group[i].snapTo(17f, velocity = 3f)
                    if (action[i] == 2) group[i].animateTo(20f, fast)
                }
            }
            for (i in group.indices) {
                group[i].animateTo(1f, fast) { finished -> if (finished) completed += i }
            }
            clock.frames()
            assertEquals(group.indices.filter { action[it] == 0 }, completed)
            for (i in group.indices) {
                if (action[i] == 0) continue
                assertEquals(17f, group[i].value)
                assertEquals(3f, group[i].velocity)
                assertEquals(action[i] == 2, group[i].isRunning)
            }
            clock.frames()
            for (i in group.indices) {
                assertEquals(listOf(1f, 17f, 20f)[action[i]], group[i].value)
            }
            assertFalse(clock.hasFrameRequested)
        }
    }

    @Test
    fun anAnimationKeepsRunningWhenTheClockIsSwappedBeforeItsFrameArrives() =
        crow.signals.root { dispose ->
            val anim = Animatable(0f)
            anim.animateTo(100f, Spring.Default)
            assertTrue(clock.hasFrameRequested)
            // A new host (or a test) installs another clock before the old one ever ticks.
            val next = TestClock()
            Motion.clock = next
            val other = Animatable(0f)
            other.animateTo(50f, Spring.Default)
            assertTrue(next.hasFrameRequested, "the new clock must be asked for a frame")
            next.frames(200)
            assertEquals(50f, other.value)
            assertEquals(100f, anim.value)
            dispose()
        }

    @Test
    fun theAnalyticSolutionStartsWhereItWasToldAndSettles() {
        val out = DoubleArray(2)
        for (spring in
            listOf(
                Spring(300.milliseconds),
                Spring(300.milliseconds, bounce = 0.4f),
                Spring(300.milliseconds, bounce = -0.5f),
            )) {
            spring.solve(x0 = 100.0, v0 = -250.0, t = 0.0, out)
            assertEquals(100.0, out[0], 1e-9)
            assertEquals(-250.0, out[1], 1e-6)
            spring.solve(100.0, -250.0, 5.0, out)
            assertTrue(abs(out[0]) < 1e-3 && abs(out[1]) < 1e-2, "settles: ${out.toList()}")
        }
    }

    @Test
    fun aGestureSnapsWithItsVelocityAndLettingGoContinuesIt() {
        // A predictive back gesture drives the value frame by frame; on release the spring must
        // carry the finger's speed, not start from rest (it felt detached from the thumb).
        val fromRest = Animatable(0.4f)
        val flung = Animatable(0.4f)
        fromRest.snapTo(0.4f)
        flung.snapTo(0.4f, velocity = 3f)
        fromRest.animateTo(1f, Spring.Calm)
        flung.animateTo(1f, Spring.Calm)
        clock.frames(2)
        assertTrue(
            flung.peek() > fromRest.peek() + 0.02f,
            "flung ${flung.peek()} vs from rest ${fromRest.peek()}",
        )
        assertEquals(0f, Animatable(0f).also { it.snapTo(1f) }.velocity)
    }

    @Test
    fun theVelocityIsTheDerivativeOfThePosition() {
        val out = DoubleArray(2)
        val before = DoubleArray(2)
        for (spring in listOf(Spring(), Spring(bounce = 0.3f), Spring(bounce = -0.4f))) {
            for (t in listOf(0.01, 0.1, 0.25)) {
                spring.solve(1.0, 3.0, t, out)
                spring.solve(1.0, 3.0, t - 1e-6, before)
                assertEquals(out[1], (out[0] - before[0]) / 1e-6, 1e-3)
            }
        }
    }

    @Test
    fun noBounceNeverOvershootsAndBounceDoes() {
        val critical = Animatable(0f)
        val bouncy = Animatable(0f)
        critical.animateTo(100f, Spring(300.milliseconds))
        bouncy.animateTo(100f, Spring(300.milliseconds, bounce = 0.5f))
        var criticalMax = 0f
        var bouncyMax = 0f
        repeat(120) {
            clock.frames()
            criticalMax = maxOf(criticalMax, critical.peek())
            bouncyMax = maxOf(bouncyMax, bouncy.peek())
        }
        assertTrue(criticalMax <= 100f, "critical overshot: $criticalMax")
        assertTrue(bouncyMax > 105f, "bounce didn't overshoot: $bouncyMax")
        assertEquals(100f, critical.peek())
        assertFalse(critical.isRunning)
        assertFalse(clock.hasFrameRequested) // nothing left to animate: no more frames
    }

    @Test
    fun retargetingMidFlightKeepsPositionAndVelocity() {
        val a = Animatable(0f)
        a.animateTo(100f)
        clock.frames(6)
        val position = a.peek()
        val velocity = a.velocity
        assertTrue(velocity > 0f)
        a.animateTo(0f) // back, while moving forward
        assertEquals(position, a.peek()) // no jump
        assertEquals(velocity, a.velocity) // and it keeps its momentum…
        clock.frames()
        assertTrue(a.peek() > position) // …so it still moves forward first, then turns
        clock.frames(120)
        assertEquals(0f, a.peek())
    }

    @Test
    fun endCallbacksSayWhetherTheAnimationFinished() {
        val a = Animatable(0f)
        val ends = ArrayList<Boolean>()
        a.animateTo(1f) { ends += it }
        clock.frames(3)
        a.animateTo(2f) { ends += it }
        assertEquals(listOf(false), ends) // interrupted
        clock.frames(120)
        assertEquals(listOf(false, true), ends)
    }

    @Test
    fun noClockOrZeroTimeScaleJumpsToTheEnd() {
        Motion.timeScale = 0f // "remove animations"
        val a = Animatable(0f)
        var finished = false
        a.animateTo(5f) { finished = it }
        assertEquals(5f, a.peek())
        assertTrue(finished)
        Motion.timeScale = 1f
        Motion.clock = null
        a.animateTo(9f)
        assertEquals(9f, a.peek())
    }

    @Test
    fun animateFloatShowsItsFirstValueAndAnimatesChanges() = root { dispose ->
        val expanded = signal(false)
        val seen = ArrayList<Float>()
        val height = animateFloat { if (expanded.value) 200f else 50f }
        renderEffect({ height.value }) { v, _ -> seen += v }
        flush()
        assertEquals(listOf(50f), seen) // nothing animates on the first frame
        expanded.value = true
        flush()
        clock.frames(3)
        assertTrue(seen.size == 4 && seen.zipWithNext().all { (a, b) -> b > a }, "$seen")
        clock.frames(120)
        assertEquals(200f, seen.last())
        dispose()
    }

    @Test
    fun aHeldTransitionNeverFreezesAnAnimation() = root { dispose ->
        val page = signal(1)
        val reply = CompletableDeferred<String>()
        val data = resource(key = { page.value }) { p -> if (p == 1) "one" else reply.await() }
        val fade = Animatable(0f)
        val shownData = ArrayList<String>()
        val shownFade = ArrayList<Float>()
        renderEffect({ data.value }) { v, _ -> shownData += v }
        renderEffect({ fade.value }) { v, _ -> shownFade += v }
        flush()
        page.value = 2 // a navigation waiting for data
        flush()
        assertTrue(isTransitionPending)
        fade.animateTo(1f)
        clock.frames(120)
        assertTrue(isTransitionPending)
        assertEquals(listOf("one"), shownData) // the held data stays…
        assertTrue(
            shownFade.size > 10 && shownFade.last() == 1f,
            "$shownFade",
        ) // …and the animation ran every frame
        reply.complete("two")
        flush()
        dispose()
    }

    @Test
    fun springRejectsBounceAtOrBelowMinusOne() {
        kotlin.test.assertFailsWith<IllegalArgumentException> { Spring(bounce = -1f) }
        kotlin.test.assertFailsWith<IllegalArgumentException> { Spring(bounce = -1.5f) }
        kotlin.test.assertFailsWith<IllegalArgumentException> { Spring(bounce = Float.NaN) }
        // Valid overdamped spring still constructs and settles.
        val overdamped = Spring(bounce = -0.5f)
        val out = DoubleArray(2)
        overdamped.solve(100.0, 0.0, 0.1, out)
        assertTrue(out[0].isFinite() && out[1].isFinite())
    }

    @Test
    fun zeroTimeScaleMidFlightSettlesRunningAnimations() {
        val anim = Animatable(0f)
        var ended = false
        anim.animateTo(100f, Spring.Default) { ended = it }
        clock.frames(2)
        assertTrue(anim.isRunning)
        assertTrue(anim.peek() in 1f..99f)

        Motion.timeScale = 0f
        clock.frames(1)
        assertFalse(anim.isRunning)
        assertEquals(100f, anim.peek())
        assertTrue(ended)
    }

    @Test
    fun bouncyPresetOvershootsAndGentleSettlesMoreSlowlyThanCalm() {
        val bouncy = Animatable(0f)
        val calm = Animatable(0f)
        val gentle = Animatable(0f)
        bouncy.animateTo(100f, Spring.Bouncy)
        calm.animateTo(100f, Spring.Calm)
        gentle.animateTo(100f, Spring.Gentle)

        var bouncyMax = 0f
        var gentleMax = 0f
        clock.frames(10)
        // After ~167 ms, Calm leads Gentle because Gentle has a longer duration.
        assertTrue(
            calm.peek() > gentle.peek(),
            "Calm (${calm.peek()}) should lead Gentle (${gentle.peek()})",
        )
        repeat(180) {
            clock.frames()
            bouncyMax = maxOf(bouncyMax, bouncy.peek())
            gentleMax = maxOf(gentleMax, gentle.peek())
        }
        assertTrue(bouncyMax > 101f, "Spring.Bouncy should overshoot target, max=$bouncyMax")
        assertTrue(gentleMax <= 100f, "Spring.Gentle must not overshoot target, max=$gentleMax")
        assertEquals(100f, bouncy.peek())
        assertEquals(100f, calm.peek())
        assertEquals(100f, gentle.peek())
        assertFalse(bouncy.isRunning)
        assertFalse(gentle.isRunning)
    }

    @Test
    fun animateFloatStopsTickingWhileOwnerIsDormantAndResumesWhenActive() {
        val target = signal(0f)
        lateinit var owner: crow.signals.Owner
        lateinit var anim: crow.signals.Read<Float>
        val dispose = root { d ->
            owner = crow.signals.currentOwner()!!
            anim = animateFloat(Spring.Calm) { target.value }
            d
        }
        flush()

        // Start animating while active.
        target.value = 100f
        flush()
        clock.frames(2)
        val mid = anim.peek()
        assertTrue(mid > 0f && mid < 100f, "expected mid-flight value, got $mid")

        // Deactivate owner: in-flight spring snaps to target and stops requesting frames.
        owner.setActive(false)
        flush()
        assertEquals(100f, anim.peek())
        clock.frames(1)
        assertFalse(clock.hasFrameRequested, "dormant animation must not keep scheduling frames")

        // Target changes while dormant snap directly without scheduling frames.
        target.value = 25f
        flush()
        assertEquals(25f, anim.peek())
        assertFalse(clock.hasFrameRequested)

        // Reactivate owner: future target changes animate smoothly again.
        owner.setActive(true)
        flush()
        target.value = 75f
        flush()
        clock.frames(2)
        assertTrue(
            anim.peek() > 25f && anim.peek() < 75f,
            "expected resumed spring, got ${anim.peek()}",
        )
        dispose()
    }

    @OptIn(SignalInspection::class)
    @Test
    fun bindToOwnerSnapsOnDeactivationBlocksFramesWhileDormantAndCleansUpOnDispose() {
        lateinit var owner: crow.signals.Owner
        lateinit var anim: Animatable
        val dispose = root { d ->
            owner = currentOwner()!!
            anim = Animatable(0f).bindToOwner()
            d
        }
        flush()

        // Active owner: animates normally.
        val ends = ArrayList<Boolean>()
        anim.animateTo(100f, Spring.Calm) { ends += it }
        clock.frames(2)
        assertTrue(anim.isRunning)
        assertTrue(anim.peek() > 0f && anim.peek() < 100f)

        // Deactivate owner: snaps to target, stops scheduling frames, interrupts onEnd(false).
        owner.setActive(false)
        flush()
        assertEquals(100f, anim.peek())
        assertFalse(anim.isRunning)
        assertEquals(listOf(false), ends)
        clock.frames(1)
        assertFalse(clock.hasFrameRequested)

        // Calling animateTo while inactive finishes synchronously without requesting frames.
        var inactiveEnded: Boolean? = null
        anim.animateTo(25f, Spring.Calm) { inactiveEnded = it }
        assertEquals(25f, anim.peek())
        assertFalse(anim.isRunning)
        assertFalse(clock.hasFrameRequested)
        assertEquals(true, inactiveEnded)

        // Reactivate owner: animates smoothly again.
        owner.setActive(true)
        flush()
        anim.animateTo(80f, Spring.Calm)
        assertTrue(anim.isRunning)
        clock.frames(2)
        assertTrue(anim.peek() > 25f && anim.peek() < 80f)

        // Disposing owner snaps in-flight spring, drops active subscribers, and blocks new frames.
        val activeRead = owner.active
        dispose()
        flush()
        assertEquals(80f, anim.peek())
        assertFalse(anim.isRunning)
        assertEquals(0, subscriberCount(activeRead))
        clock.frames(1)
        assertFalse(clock.hasFrameRequested)

        anim.animateTo(10f, Spring.Calm)
        assertEquals(10f, anim.peek())
        assertFalse(anim.isRunning)
        assertFalse(clock.hasFrameRequested)
    }

    @Test
    fun bindToOwnerSupportsExplicitOwnerRebindingAndNullNoOp() {
        // Null owner leaves Animatable unbound and animating normally.
        val unbound = Animatable(0f).bindToOwner(null)
        unbound.animateTo(50f, Spring.Calm)
        assertTrue(unbound.isRunning)
        unbound.snapTo(50f)

        lateinit var owner1: crow.signals.Owner
        lateinit var owner2: crow.signals.Owner
        val dispose1 = root { d ->
            owner1 = currentOwner()!!
            d
        }
        val dispose2 = root { d ->
            owner2 = currentOwner()!!
            d
        }
        flush()

        // Explicit owner from outside any owner scope.
        val anim = Animatable(0f).bindToOwner(owner1)
        anim.animateTo(100f, Spring.Calm)
        clock.frames(2)
        assertTrue(anim.isRunning)

        // Rebinding to a live active owner keeps the spring running and detaches from owner1.
        anim.bindToOwner(owner2)
        assertTrue(anim.isRunning)
        owner1.setActive(false)
        flush()
        assertTrue(anim.isRunning, "deactivating old owner must not snap rebound animatable")

        // Deactivating the new owner snaps it even if a frame ticks before flush.
        owner2.setActive(false)
        clock.frames(1)
        assertFalse(anim.isRunning)
        assertEquals(100f, anim.peek())

        dispose1()
        dispose2()
    }

    @OptIn(SignalInspection::class)
    @Test
    fun isRunningSignalAllocatesLazilyAndTracksTransitions() {
        var signalsCreated = 0
        val inspector =
            object : crow.signals.SignalInspector {
                override fun onSignalCreated(
                    signal: crow.signals.Read<*>,
                    owner: crow.signals.Owner?,
                ) {
                    signalsCreated++
                }
            }
        lateinit var anim: Animatable
        crow.signals.installSignalInspector(inspector)
        try {
            anim = Animatable(0f)
            anim.animateTo(100f, Spring.Calm)
            clock.frames(2)
            assertEquals(1, signalsCreated, "unobserved isRunning must not allocate a 2nd signal")
        } finally {
            crow.signals.uninstallSignalInspector()
        }

        // Subscribe to isRunning mid-flight and verify it observes true -> false on snapTo/settle.
        val observed = ArrayList<Boolean>()
        val dispose = root { d ->
            renderEffect({ anim.isRunning }) { r, _ -> observed += r }
            d
        }
        flush()
        assertEquals(listOf(true), observed)

        anim.snapTo(100f)
        flush()
        assertEquals(listOf(true, false), observed)

        anim.animateTo(0f, Spring.Calm)
        flush()
        assertEquals(listOf(true, false, true), observed)

        clock.frames(180)
        flush()
        assertEquals(listOf(true, false, true, false), observed)
        dispose()
    }
}

class SpringMotionTest {
    @Test
    fun aSampledMotionSettlesAndRetargetsWithItsVelocity() {
        val m = SpringMotion()
        m.snap(0f)
        m.start(100f, Spring(kotlin.time.Duration.parse("300ms")))
        var t = 0L
        repeat(5) {
            t += 16_666_667
            m.sample(t, 1f)
        }
        val v = m.velocity
        val x = m.value
        assertTrue(x in 1f..99f && v > 0f)
        m.start(0f, Spring.Default) // back, mid-flight
        t += 16_666_667
        m.sample(t, 1f)
        assertTrue(m.value > x, "keeps its momentum first: ${m.value} vs $x")
        repeat(200) {
            t += 16_666_667
            m.sample(t, 1f)
        }
        assertFalse(m.isRunning)
        assertEquals(0f, m.value)
    }

    @Test
    fun zeroTimeScaleJumpsToTheEnd() {
        val m = SpringMotion()
        m.snap(1f)
        m.start(5f, Spring.Default)
        assertFalse(m.sample(1L, 0f))
        assertEquals(5f, m.value)
    }
}
