package crow.state

import crow.signals.Owner
import crow.signals.SignalInspection
import crow.signals.currentOwner
import crow.signals.effect
import crow.signals.flush
import crow.signals.onCleanup
import crow.signals.root
import crow.signals.subscriberCount
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job

/**
 * 200-seed randomized property test verifying SCXML transition/disposal ordering invariants, timer
 * & invoke cancellation hygiene, and zero reactive `subscriberCount` leaks.
 */
class StateMachinePropertyTest {

    private sealed interface PropState {
        data object Idle : PropState

        sealed interface Active : PropState {
            data class StepA(val n: Int) : Active

            data class StepB(val n: Int) : Active
        }

        data class Done(val code: Int) : PropState
    }

    private sealed interface PropEvent {
        data class GoA(val n: Int) : PropEvent

        data class GoB(val n: Int) : PropEvent

        data object Finish : PropEvent

        data object Reset : PropEvent

        data class Bump(val delta: Int) : PropEvent
    }

    @OptIn(SignalInspection::class)
    @Test
    fun randomized200SeedTransitionOrderAndZeroLeakInvariants() {
        for (seed in 1..200) {
            val rng = Random(seed)
            val clock = TestMachineClock()

            // Track currently live states (should match exact hierarchy invariants at all times).
            val liveOwners = LinkedHashSet<String>()
            val liveCoroutines = LinkedHashSet<Int>()
            val currentJobs = HashMap<String, Job>()
            val activeDeferreds = ArrayList<Pair<Int, CompletableDeferred<Int>>>()
            var nextInvokeId = 0

            lateinit var rootOwner: Owner
            lateinit var machine: StateMachine<PropState, PropEvent>
            var observedState: PropState? = null

            val disposeRoot = root { d ->
                rootOwner = checkNotNull(currentOwner())
                machine =
                    stateMachine<PropState, PropEvent>(
                        initial = PropState.Idle,
                        clock = clock,
                    ) {
                        state<PropState.Idle> {
                            onEntry {
                                assertTrue(
                                    liveOwners.add("Idle"),
                                    "seed=$seed duplicate Idle entry",
                                )
                                onCleanup {
                                    assertTrue(
                                        liveOwners.remove("Idle"),
                                        "seed=$seed double Idle cleanup",
                                    )
                                }
                            }
                            on<PropEvent.GoA>(guard = { it.n >= 0 }) { e ->
                                transitionTo(PropState.Active.StepA(e.n))
                            }
                        }

                        state<PropState.Active> {
                            onEntry {
                                assertTrue(
                                    liveOwners.add("Active"),
                                    "seed=$seed duplicate Active entry",
                                )
                                onCleanup {
                                    assertTrue(
                                        liveOwners.remove("Active"),
                                        "seed=$seed double Active cleanup",
                                    )
                                }
                            }
                            onExit {
                                // Innermost-first invariant: child invokes & timers must already be
                                // cancelled!
                                currentJobs["StepA"]?.let { j ->
                                    assertTrue(
                                        j.isCancelled || j.isCompleted,
                                        "seed=$seed StepA job still active in Active onExit",
                                    )
                                }
                                currentJobs["StepB"]?.let { j ->
                                    assertTrue(
                                        j.isCancelled || j.isCompleted,
                                        "seed=$seed StepB job still active in Active onExit",
                                    )
                                }
                                assertEquals(
                                    0,
                                    clock.pendingCount,
                                    "seed=$seed leaked timer before Active onExit",
                                )
                            }
                            after(12.seconds, pauseWhenInactive = true) {
                                transitionTo(PropState.Done(-1))
                            }
                            on<PropEvent.Reset> { transitionTo(PropState.Idle) }
                            on<PropEvent.Finish> { transitionTo(PropState.Done(100)) }

                            state<PropState.Active.StepA> {
                                onEntry {
                                    assertTrue(
                                        "Active" in liveOwners,
                                        "seed=$seed StepA entered without Active",
                                    )
                                    assertTrue(
                                        liveOwners.add("StepA"),
                                        "seed=$seed duplicate StepA entry",
                                    )
                                    onCleanup {
                                        assertTrue(
                                            liveOwners.remove("StepA"),
                                            "seed=$seed double StepA cleanup",
                                        )
                                    }
                                }
                                onExit {
                                    // Service cancellation must happen BEFORE onExit!
                                    currentJobs["StepA"]?.let { j ->
                                        assertTrue(
                                            j.isCancelled || j.isCompleted,
                                            "seed=$seed StepA invoke still active in onExit",
                                        )
                                    }
                                }
                                invoke(
                                    id = "fetchA",
                                    run = {
                                        val id = nextInvokeId++
                                        val deferred = CompletableDeferred<Int>()
                                        currentJobs["StepA"] = checkNotNull(coroutineContext[Job])
                                        liveCoroutines.add(id)
                                        activeDeferreds.add(id to deferred)
                                        try {
                                            deferred.await()
                                        } finally {
                                            liveCoroutines.remove(id)
                                        }
                                    },
                                    onDone = { code -> transitionTo(PropState.Done(code)) },
                                    onError = { transitionTo(PropState.Idle) },
                                )
                                after(5.seconds, pauseWhenInactive = true) {
                                    transitionTo(PropState.Active.StepB(current.n + 1))
                                }
                                on<PropEvent.GoB> { e -> transitionTo(PropState.Active.StepB(e.n)) }
                                on<PropEvent.Bump> { e ->
                                    stay(PropState.Active.StepA(current.n + e.delta))
                                }
                            }

                            state<PropState.Active.StepB> {
                                onEntry {
                                    assertTrue(
                                        "Active" in liveOwners,
                                        "seed=$seed StepB entered without Active",
                                    )
                                    assertTrue(
                                        liveOwners.add("StepB"),
                                        "seed=$seed duplicate StepB entry",
                                    )
                                    onCleanup {
                                        assertTrue(
                                            liveOwners.remove("StepB"),
                                            "seed=$seed double StepB cleanup",
                                        )
                                    }
                                }
                                onExit {
                                    currentJobs["StepB"]?.let { j ->
                                        assertTrue(
                                            j.isCancelled || j.isCompleted,
                                            "seed=$seed StepB invoke still active in onExit",
                                        )
                                    }
                                }
                                invoke(
                                    id = "fetchB",
                                    run = {
                                        val id = nextInvokeId++
                                        val deferred = CompletableDeferred<Int>()
                                        currentJobs["StepB"] = checkNotNull(coroutineContext[Job])
                                        liveCoroutines.add(id)
                                        activeDeferreds.add(id to deferred)
                                        try {
                                            deferred.await()
                                        } finally {
                                            liveCoroutines.remove(id)
                                        }
                                    },
                                    onDone = { code -> transitionTo(PropState.Done(code)) },
                                    onError = { transitionTo(PropState.Idle) },
                                )
                                on<PropEvent.GoA> { e -> transitionTo(PropState.Active.StepA(e.n)) }
                            }
                        }

                        state<PropState.Done> {
                            onEntry {
                                assertTrue(
                                    liveOwners.add("Done"),
                                    "seed=$seed duplicate Done entry",
                                )
                                onCleanup {
                                    assertTrue(
                                        liveOwners.remove("Done"),
                                        "seed=$seed double Done cleanup",
                                    )
                                }
                            }
                            on<PropEvent.Reset> { transitionTo(PropState.Idle) }
                        }
                    }
                effect({ machine.state }) { s, _ -> observedState = s }
                d
            }
            flush()

            // Run 30 randomized operations per seed.
            repeat(30) {
                when (rng.nextInt(9)) {
                    0 -> machine.send(PropEvent.GoA(rng.nextInt(-2, 10)))
                    1 -> machine.send(PropEvent.GoB(rng.nextInt(0, 10)))
                    2 -> machine.send(PropEvent.Bump(rng.nextInt(1, 5)))
                    3 -> machine.send(PropEvent.Finish)
                    4 -> machine.send(PropEvent.Reset)
                    5 -> clock.advanceBy(rng.nextInt(1, 8).seconds)
                    6 -> {
                        rootOwner.setActive(rng.nextBoolean())
                        flush()
                    }
                    7 -> {
                        if (activeDeferreds.isNotEmpty()) {
                            val idx = rng.nextInt(activeDeferreds.size)
                            val (_, def) = activeDeferreds.removeAt(idx)
                            if (rng.nextBoolean()) {
                                def.complete(rng.nextInt(1, 50))
                            } else {
                                def.completeExceptionally(RuntimeException("boom"))
                            }
                        }
                    }
                    8 -> flush()
                }
                flush()

                // Verify liveOwners matches current state hierarchy exactly.
                val expectedOwners =
                    when (machine.peek()) {
                        PropState.Idle -> setOf("Idle")
                        is PropState.Active.StepA -> setOf("Active", "StepA")
                        is PropState.Active.StepB -> setOf("Active", "StepB")
                        is PropState.Done -> setOf("Done")
                    }
                assertEquals(
                    expectedOwners,
                    liveOwners,
                    "seed=$seed owner mismatch for ${machine.peek()}",
                )
                if (rootOwner.isActive) {
                    assertEquals(machine.peek(), observedState, "seed=$seed observer stale")
                }
            }

            // Dispose root and assert zero leaks: owners, invokes, timers, and reactive
            // subscribers!
            disposeRoot()
            flush()
            assertTrue(liveOwners.isEmpty(), "seed=$seed leaked owners: $liveOwners")
            assertTrue(liveCoroutines.isEmpty(), "seed=$seed leaked invokes: $liveCoroutines")
            assertEquals(0, clock.pendingCount, "seed=$seed leaked timers: ${clock.pendingCount}")
            assertEquals(
                0,
                subscriberCount(machine.stateSignal),
                "seed=$seed leaked stateSignal subscribers",
            )
            assertEquals(
                0,
                subscriberCount(rootOwner.active),
                "seed=$seed leaked Owner.active subscribers",
            )
        }
    }
}
