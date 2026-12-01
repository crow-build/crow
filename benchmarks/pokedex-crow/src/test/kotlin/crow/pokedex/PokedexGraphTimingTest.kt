package crow.pokedex

import crow.inject.createGraph
import crow.signals.Reactivity
import crow.signals.Scheduler
import kotlin.test.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Test

/**
 * JVM micro-measurement of `createGraph<PokedexGraph>()` instantiation latency
 * (`docs/proposal/INJECT.md` §5 & §7).
 */
class PokedexGraphTimingTest {
    private lateinit var previousScheduler: Scheduler

    @Before
    fun setUp() {
        previousScheduler = Reactivity.scheduler
        Reactivity.scheduler = Scheduler.Manual
    }

    @After
    fun tearDown() {
        Reactivity.scheduler = previousScheduler
    }

    @Test
    fun measureCreateGraphWarmMedianLatency() {
        val theme = ThemeState(UiTheme.FOLLOW_SYSTEM, initialSystemDark = false)

        // Warm up JIT before recording timings.
        repeat(500) {
            val g = createGraph<PokedexGraph>(theme)
            g.close()
        }

        val iterations = 1_000
        val samplesNs = LongArray(iterations)
        for (i in 0 until iterations) {
            val start = System.nanoTime()
            val g = createGraph<PokedexGraph>(theme)
            val elapsed = System.nanoTime() - start
            samplesNs[i] = elapsed
            g.close()
        }

        samplesNs.sort()
        val medianNs = samplesNs[iterations / 2]
        val p95Ns = samplesNs[(iterations * 95) / 100]
        val meanNs = samplesNs.sum() / iterations
        println(
            "[PokedexGraphTiming] createGraph<PokedexGraph>() over $iterations warm JVM iterations: " +
                "median=${medianNs}ns (${"%.3f".format(medianNs / 1_000.0)}us), " +
                "p95=${p95Ns}ns (${"%.3f".format(p95Ns / 1_000.0)}us), " +
                "mean=${meanNs}ns (${"%.3f".format(meanNs / 1_000.0)}us)"
        )

        assertTrue(medianNs >= 0L)
        assertTrue(
            medianNs < 50_000_000L,
            "Expected warm createGraph median < 50ms, was ${medianNs}ns",
        )
    }
}
