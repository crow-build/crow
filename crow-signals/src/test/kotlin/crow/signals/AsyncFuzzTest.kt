package crow.signals

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.fail
import kotlinx.coroutines.CompletableDeferred

/**
 * E3, async part: random graphs of signals (some on the immediate lane), keyed resources (some
 * keyed on other resources), derived values and bindings, driven by random writes, flushes,
 * out-of-order resolutions and action runs that commit or fail in any order, checked after every
 * flush against a deliberately naive reference model of RFC §5.4:
 *
 * - a resource starts a run when its key changes; only the latest run can land;
 * - a resource that already shows a value and starts a run holds a transition, together with the
 *   default-lane signals written since the previous flush (it joins the transition if one is held);
 * - the transition commits when none of its resources is still loading;
 * - an action's writes are invisible until it commits, then apply together; a failed run applies
 *   nothing;
 * - while it is held, a binding that depends (through derived values) on a held signal or resource
 *   keeps what it showed; every other binding shows its value over the latest state.
 */
private fun resourceValue(r: Int, key: Int) = key * 10 + r

/** One action run: its staged writes, whether it fails, and the reply it waits for. */
private class Plan(val writes: List<Pair<Int, Int>>, val fail: Boolean) {
    val reply = CompletableDeferred<Unit>()

    /** What commits: one write per signal, its last staged value (in first-write order). */
    val committed: List<Pair<Int, Int>>
        get() = LinkedHashMap<Int, Int>().apply { for ((s, v) in writes) this[s] = v }.toList()
}

class AsyncFuzzTest {

    /** A node of the generated graph: a signal, resource, derived value or binding, by index. */
    private sealed interface Ref {
        data class Sig(val i: Int) : Ref

        data class Res(val i: Int) : Ref

        data class Der(val i: Int) : Ref
    }

    private class Spec(
        val signals: Int,
        val immediate: BooleanArray,
        /** Resource i's key is the sum of these refs (signals or earlier resources), mod 4. */
        val resourceKeys: List<List<Ref>>,
        /** Derived i is the sum of these refs (signals, resources, earlier derived values). */
        val derived: List<List<Ref>>,
        /** Binding i shows the sum of these refs. */
        val bindings: List<List<Ref>>,
    )

    private fun generate(rnd: Random): Spec {
        val s = rnd.nextInt(2, 6)
        val immediate = BooleanArray(s) { rnd.nextInt(10) < 3 }
        val r = rnd.nextInt(1, 4)
        val keys =
            List(r) { i ->
                List(rnd.nextInt(1, 3)) {
                    if (i > 0 && rnd.nextInt(4) == 0) Ref.Res(rnd.nextInt(i))
                    else Ref.Sig(rnd.nextInt(s))
                }
            }
        val d = rnd.nextInt(0, 4)
        val derived =
            List(d) { i ->
                List(rnd.nextInt(1, 3)) {
                    when (rnd.nextInt(3)) {
                        0 -> Ref.Sig(rnd.nextInt(s))
                        1 -> Ref.Res(rnd.nextInt(r))
                        else -> if (i > 0) Ref.Der(rnd.nextInt(i)) else Ref.Sig(rnd.nextInt(s))
                    }
                }
            }
        val bindings =
            List(rnd.nextInt(2, 7)) {
                List(rnd.nextInt(1, 4)) {
                    when (rnd.nextInt(3)) {
                        0 -> Ref.Sig(rnd.nextInt(s))
                        1 -> Ref.Res(rnd.nextInt(r))
                        else -> if (d > 0) Ref.Der(rnd.nextInt(d)) else Ref.Res(rnd.nextInt(r))
                    }
                }
            }
        return Spec(s, immediate, keys, derived, bindings)
    }

    // --- Reference model --------------------------------------------------------------------

    private class Model(val spec: Spec) {
        val sig = IntArray(spec.signals)
        val runKey = IntArray(spec.resourceKeys.size) { -1 }
        val inFlight = BooleanArray(spec.resourceKeys.size)
        val settled = IntArray(spec.resourceKeys.size)
        val hasValue = BooleanArray(spec.resourceKeys.size)
        val shown = IntArray(spec.bindings.size)
        val written = HashSet<Int>()
        var holding = false
        val heldSignals = HashSet<Int>()
        val heldResources = HashSet<Int>()

        fun eval(ref: Ref): Int =
            when (ref) {
                is Ref.Sig -> sig[ref.i]
                is Ref.Res -> settled[ref.i]
                is Ref.Der -> spec.derived[ref.i].sumOf { eval(it) }
            }

        /** Resource r's key, or null while a resource it is keyed on has no value (it waits). */
        fun key(r: Int): Int? {
            val refs = spec.resourceKeys[r]
            if (refs.any { it is Ref.Res && !hasValue[it.i] }) return null
            return refs.sumOf { eval(it) } % 4
        }

        fun dependsOnHeld(ref: Ref): Boolean =
            when (ref) {
                is Ref.Sig -> ref.i in heldSignals
                is Ref.Res -> ref.i in heldResources
                is Ref.Der -> spec.derived[ref.i].any { dependsOnHeld(it) }
            }

        fun write(s: Int, v: Int) {
            if (sig[s] == v) return
            sig[s] = v
            written += s
        }

        /** What a flush does, after the resolutions that preceded it landed. */
        fun flush() {
            var changed = true
            while (changed) {
                changed = false
                for (r in runKey.indices) {
                    val k = key(r) ?: continue
                    if (k == runKey[r]) continue
                    runKey[r] = k
                    inFlight[r] = true
                    changed = true
                    if (hasValue[r]) {
                        // It shows a value and loads again: hold it with this batch's default-lane
                        // writes.
                        holding = true
                        heldResources += r
                        for (s in written) if (!spec.immediate[s]) heldSignals += s
                    }
                }
            }
            if (holding && heldResources.none { inFlight[it] }) {
                holding = false
                heldResources.clear()
                heldSignals.clear()
            }
            for (b in shown.indices) {
                val refs = spec.bindings[b]
                if (!(holding && refs.any { dependsOnHeld(it) })) shown[b] = refs.sumOf { eval(it) }
            }
            written.clear()
        }

        fun resolve(r: Int) {
            inFlight[r] = false
            hasValue[r] = true
            settled[r] = resourceValue(r, runKey[r])
        }
    }

    // --- The real graph ---------------------------------------------------------------------

    private class Real(spec: Spec) {
        val signals =
            List(spec.signals) {
                signal(0, lane = if (spec.immediate[it]) Lane.Immediate else Lane.Default)
            }
        val replies = HashMap<Int, CompletableDeferred<Int>>() // resource → reply of its latest run
        val resources = ArrayList<Resource<Int>>()
        val derived = ArrayList<Read<Int>>()
        val shown = IntArray(spec.bindings.size) { Int.MIN_VALUE }
        lateinit var dispose: () -> Unit
        lateinit var act: Action<Plan, Unit>

        fun read(ref: Ref): Int =
            when (ref) {
                is Ref.Sig -> signals[ref.i].value
                is Ref.Res -> resources[ref.i].value
                is Ref.Der -> derived[ref.i].value
            }

        init {
            root { d ->
                dispose = d
                for ((r, keyRefs) in spec.resourceKeys.withIndex()) {
                    resources +=
                        resource(key = { keyRefs.sumOf { read(it) } % 4 }) { _ ->
                            val reply = CompletableDeferred<Int>()
                            replies[r] = reply
                            reply.await()
                        }
                }
                for (refs in spec.derived) derived += derived { refs.sumOf { read(it) } }
                for ((b, refs) in spec.bindings.withIndex()) {
                    renderEffect({ refs.sumOf { read(it) } }) { v, _ -> shown[b] = v }
                }
                act = action { plan ->
                    for ((sig, v) in plan.writes) signals[sig].value = v
                    plan.reply.await()
                    if (plan.fail) error("rejected")
                }
            }
        }
    }

    @Test
    fun asyncGraphsMatchTheReferenceModel() {
        val seeds = System.getProperty("crow.fuzz.seeds")?.toIntOrNull() ?: 2000
        for (seed in 0 until seeds) runSeed(seed)
    }

    private fun runSeed(seed: Int) {
        val rnd = Random(seed)
        val spec = generate(rnd)
        val trace =
            StringBuilder("seed $seed\n")
                .append(
                    "immediate ${spec.immediate.toList()}\nresource keys ${spec.resourceKeys}\nderived ${spec.derived}\nbindings ${spec.bindings}\n"
                )
        reactiveTest {
            val model = Model(spec)
            val real = Real(spec)
            model.flush() // every resource starts its first run
            fun resolveAll() {
                // Initial loads: land every run, in order, until nothing is in flight.
                while (model.inFlight.any { it }) {
                    val r = model.inFlight.indexOfFirst { it }
                    real.replies.getValue(r).complete(resourceValue(r, model.runKey[r]))
                    model.resolve(r)
                    flush()
                    model.flush()
                }
            }
            resolveAll()
            check(model, real, trace.append("setup\n"))

            val runs = ArrayList<Plan>()
            repeat(40) {
                when (rnd.nextInt(13)) {
                    10 ->
                        if (runs.size < 3) {
                            val plan =
                                Plan(
                                    List(rnd.nextInt(1, 3)) {
                                        rnd.nextInt(spec.signals) to rnd.nextInt(4)
                                    },
                                    fail = rnd.nextInt(4) == 0,
                                )
                            trace.append(
                                "start action ${plan.writes}${if (plan.fail) " (fails)" else ""}\n"
                            )
                            real.act(plan)
                            runs += plan
                        }
                    in 11..12 ->
                        if (runs.isNotEmpty()) {
                            val plan = runs.removeAt(rnd.nextInt(runs.size))
                            trace.append("finish action ${plan.writes}\nflush\n")
                            plan.reply.complete(Unit)
                            if (!plan.fail)
                                for ((sig, v) in plan.committed) model.write(
                                    sig,
                                    v,
                                ) // committed together
                            flush()
                            model.flush()
                            check(model, real, trace)
                        }
                    in 0..5 -> {
                        val s = rnd.nextInt(spec.signals)
                        val v = rnd.nextInt(4)
                        trace.append("write s$s=$v\n")
                        real.signals[s].value = v
                        model.write(s, v)
                        if (rnd.nextBoolean()) {
                            trace.append("flush\n")
                            flush()
                            model.flush()
                            check(model, real, trace)
                        }
                    }
                    in 6..7 -> {
                        val open = model.inFlight.indices.filter { model.inFlight[it] }
                        if (open.isNotEmpty()) {
                            val r = open[rnd.nextInt(open.size)]
                            trace.append("resolve r$r (key ${model.runKey[r]})\n")
                            real.replies.getValue(r).complete(resourceValue(r, model.runKey[r]))
                            model.resolve(r)
                        }
                        trace.append("flush\n")
                        flush()
                        model.flush()
                        check(model, real, trace)
                    }
                    else -> {
                        trace.append("flush\n")
                        flush()
                        model.flush()
                        check(model, real, trace)
                    }
                }
            }
            // Land everything: the transition must commit and every binding show the latest state.
            for (plan in runs) {
                trace.append("finish action ${plan.writes}\n")
                plan.reply.complete(Unit)
                if (!plan.fail) for ((sig, v) in plan.committed) model.write(sig, v)
                flush()
                model.flush()
                check(model, real, trace)
            }
            while (model.inFlight.any { it }) {
                val r = model.inFlight.indexOfFirst { it }
                trace.append("final resolve r$r\n")
                real.replies.getValue(r).complete(resourceValue(r, model.runKey[r]))
                model.resolve(r)
                flush()
                model.flush()
                check(model, real, trace)
            }
            if (isTransitionPending) fail("$trace\ntransition still held after everything landed")
            real.dispose()
            flush()
        }
    }

    private fun check(model: Model, real: Real, trace: StringBuilder) {
        val expected = model.shown.toList()
        val actual = real.shown.toList()
        if (expected != actual) {
            fail(
                "$trace\nbindings: expected $expected, was $actual (held: ${model.holding}, signals ${model.heldSignals}, resources ${model.heldResources})"
            )
        }
        if (model.holding != isTransitionPending) {
            fail("$trace\ntransition held: expected ${model.holding}, was $isTransitionPending")
        }
    }
}
