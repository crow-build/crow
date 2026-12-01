package crow.signals

import kotlin.random.Random
import kotlin.test.Test

/**
 * Differential fuzzing of the reactive core against a naive reference evaluator (RFC §22, E3).
 *
 * Each seed builds a random graph of signals, derived values (owned, lazy and unowned; some with
 * conditional, i.e. dynamic, dependencies) and effects, then applies a random sequence of writes,
 * reads, flushes and disposals. Checked at every step:
 *
 * - **Freshness:** every read returns the reference value; after a flush, every live effect has
 *   seen the reference value of its expression.
 * - **No glitches:** every computation, when it runs, produces the reference value — it never sees
 *   a mix of old and new inputs.
 * - **Minimal derived recomputation:** a derived value recomputes only if one of the dependencies
 *   it read last time has a new version.
 * - **Exact effect scheduling:** an effect's track re-runs in a flush if and only if one of the
 *   dependencies it read last time has a new version, and at most once.
 * - **No leaks:** after disposal, no node has subscribers left.
 *
 * Seeds: `-Pcrow.fuzz.seeds=N` (default 2000; the E3 gate is 100,000).
 */
class DifferentialFuzzTest {

    @Test
    fun reactiveCoreMatchesReferenceEvaluator() {
        val seeds = System.getProperty("crow.fuzz.seeds")?.toIntOrNull() ?: 2000
        for (seed in 0 until seeds) {
            resetRuntime()
            try {
                FuzzCase(seed).run()
            } catch (e: Throwable) {
                throw AssertionError("Fuzz seed $seed failed: ${e.message}", e)
            } finally {
                resetRuntime()
            }
        }
    }
}

private sealed interface Expr {
    data class Sum(val deps: List<Int>) : Expr

    data class Cond(val cond: Int, val ifEven: Int, val ifOdd: Int) : Expr

    data class Mod(val dep: Int, val modulus: Int) : Expr
}

private fun Expr.eval(read: (Int) -> Int): Int =
    when (this) {
        is Expr.Sum -> deps.sumOf(read)
        is Expr.Cond -> if (read(cond) % 2 == 0) read(ifEven) else read(ifOdd)
        is Expr.Mod -> read(dep) % modulus
    }

private fun randomExpr(rnd: Random, below: Int): Expr =
    when (rnd.nextInt(3)) {
        0 -> Expr.Sum(List(rnd.nextInt(1, 4)) { rnd.nextInt(below) })
        1 -> Expr.Cond(rnd.nextInt(below), rnd.nextInt(below), rnd.nextInt(below))
        else -> Expr.Mod(rnd.nextInt(below), rnd.nextInt(2, 4))
    }

private class FuzzCase(seed: Int) {
    private val rnd = Random(seed)
    private val signalCount = rnd.nextInt(1, 6)
    private val derivedCount = rnd.nextInt(1, 15)
    private val nodeCount = signalCount + derivedCount
    private val effectCount = rnd.nextInt(1, 6)

    private val derivedExprs = List(derivedCount) { randomExpr(rnd, signalCount + it) }
    private val effectExprs = List(effectCount) { randomExpr(rnd, nodeCount) }

    // Reference model.
    private val refSignals = IntArray(signalCount) { rnd.nextInt(5) }
    private val versions =
        IntArray(
            nodeCount
        ) // mirrors node versions: signals on changing writes, derived on changed results
    private val lastComputed = arrayOfNulls<Int>(derivedCount)

    // Crow graph.
    private val signals = List(signalCount) { signal(refSignals[it]) }
    private val derivedNodes = ArrayList<Derived<Int>>(derivedCount)
    private val effectHandles = ArrayList<Disposable>(effectCount)
    private val rootOwner: Owner = detachedRoot { currentOwner()!! }

    // Observations.
    private val readStack = ArrayList<MutableList<Pair<Int, Int>>>()
    private val derivedDeps = arrayOfNulls<List<Pair<Int, Int>>>(derivedCount)
    private val recomputesSinceWrite = IntArray(derivedCount)
    private val effectDeps = arrayOfNulls<List<Pair<Int, Int>>>(effectCount)
    private val effectTrackRuns = IntArray(effectCount)
    private val effectSeen = arrayOfNulls<Int>(effectCount)
    private val effectDisposed = BooleanArray(effectCount)
    private val log = ArrayList<String>()

    private fun reference(node: Int, memo: HashMap<Int, Int> = HashMap()): Int {
        if (node < signalCount) return refSignals[node]
        memo[node]?.let {
            return it
        }
        val v = derivedExprs[node - signalCount].eval { reference(it, memo) }
        memo[node] = v
        return v
    }

    private fun crowRead(node: Int): Int {
        val v =
            if (node < signalCount) signals[node].value else derivedNodes[node - signalCount].value
        readStack.lastOrNull()?.add(node to versions[node])
        return v
    }

    private fun fail(message: String): Nothing =
        kotlin.test.fail("$message\nops: ${log.joinToString(" | ")}")

    fun run() {
        for (d in 0 until derivedCount) {
            val owned = rnd.nextInt(3) != 0
            val lazy = rnd.nextBoolean()
            val node =
                runWithOwner(if (owned) rootOwner else null) {
                    derived(lazy = lazy) { computeDerived(d) }
                }
            derivedNodes += node
            log +=
                "d$d(${if (owned) "owned" else "unowned"}${if (lazy) ",lazy" else ""})=${derivedExprs[d]}"
        }
        for (e in 0 until effectCount) {
            effectHandles +=
                runWithOwner(rootOwner) {
                    effect({ trackEffect(e) }) { v, _ -> effectSeen[e] = v }
                }
            log += "e$e=${effectExprs[e]}"
        }
        checkedFlush()

        repeat(40) {
            when (rnd.nextInt(20)) {
                in 0..9 -> write()
                in 10..14 -> readDerived()
                in 15..18 -> checkedFlush()
                else -> disposeEffect()
            }
        }
        checkedFlush()

        rootOwner.dispose()
        for (s in 0 until signalCount) {
            if (subscribers(signals[s]) != 0) fail("signal $s still has subscribers after disposal")
        }
        for (d in 0 until derivedCount) {
            if (subscribers(derivedNodes[d]) != 0)
                fail("derived $d still has subscribers after disposal")
        }
    }

    private fun computeDerived(d: Int): Int {
        val previousDeps = derivedDeps[d]
        if (previousDeps != null && previousDeps.none { (n, v) -> versions[n] != v }) {
            fail("d$d recomputed although none of its dependencies changed")
        }
        if (++recomputesSinceWrite[d] > 1) fail("d$d recomputed twice without an intervening write")
        readStack.add(ArrayList())
        val value = derivedExprs[d].eval(::crowRead)
        derivedDeps[d] = readStack.removeAt(readStack.lastIndex)
        val expected = reference(signalCount + d)
        if (value != expected) fail("glitch: d$d computed $value, reference $expected")
        if (lastComputed[d] != value) {
            lastComputed[d] = value
            versions[signalCount + d]++
        }
        return value
    }

    private fun trackEffect(e: Int): Int {
        effectTrackRuns[e]++
        readStack.add(ArrayList())
        val value = effectExprs[e].eval(::crowRead)
        effectDeps[e] = readStack.removeAt(readStack.lastIndex)
        val expected = effectExprs[e].eval { reference(it) }
        if (value != expected) fail("glitch: e$e tracked $value, reference $expected")
        return value
    }

    private fun write() {
        val s = rnd.nextInt(signalCount)
        val v = rnd.nextInt(5)
        log += "s$s=$v"
        if (refSignals[s] != v) {
            refSignals[s] = v
            versions[s]++
        }
        recomputesSinceWrite.fill(0)
        signals[s].value = v
    }

    private fun readDerived() {
        val d = rnd.nextInt(derivedCount)
        log += "read d$d"
        val value = if (rnd.nextBoolean()) derivedNodes[d].value else derivedNodes[d].peek()
        val expected = reference(signalCount + d)
        if (value != expected) fail("stale read: d$d = $value, reference $expected")
    }

    private fun disposeEffect() {
        val e = rnd.nextInt(effectCount)
        log += "dispose e$e"
        effectHandles[e].dispose()
        effectDisposed[e] = true
    }

    private fun checkedFlush() {
        log += "flush"
        val runsBefore = effectTrackRuns.copyOf()
        val depsBefore = effectDeps.copyOf()
        flush()
        for (e in 0 until effectCount) {
            val runs = effectTrackRuns[e] - runsBefore[e]
            if (effectDisposed[e]) {
                if (runs != 0) fail("disposed e$e re-ran")
                continue
            }
            if (runs > 1) fail("e$e track ran $runs times in one flush")
            val shouldRerun = depsBefore[e].orEmpty().any { (n, v) -> versions[n] != v }
            if ((runs == 1) != shouldRerun) {
                fail(
                    "e$e re-ran=${runs == 1} but a dependency changed=$shouldRerun (deps ${depsBefore[e]})"
                )
            }
            val expected = effectExprs[e].eval { reference(it) }
            if (effectSeen[e] != expected) fail("e$e saw ${effectSeen[e]}, reference $expected")
        }
    }
}
