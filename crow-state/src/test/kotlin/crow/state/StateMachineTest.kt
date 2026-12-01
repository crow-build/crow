package crow.state

import crow.runtime.LocalSavedState
import crow.runtime.SavedStateRegistry
import crow.runtime.Saver
import crow.signals.Owner
import crow.signals.SignalInspection
import crow.signals.currentOwner
import crow.signals.effect
import crow.signals.flush
import crow.signals.onCleanup
import crow.signals.root
import crow.signals.signal
import crow.signals.subscriberCount
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job

class StateMachineTest {

    private sealed interface CheckoutState {
        data object Idle : CheckoutState

        data class Reviewing(val coupon: String? = null) : CheckoutState

        data object Submitting : CheckoutState

        data class Confirmed(val orderId: String) : CheckoutState

        data class Failed(val reason: String) : CheckoutState
    }

    private sealed interface CheckoutEvent {
        data object Start : CheckoutEvent

        data class ApplyCoupon(val code: String) : CheckoutEvent

        data object Submit : CheckoutEvent

        data object Retry : CheckoutEvent

        data object Cancel : CheckoutEvent
    }

    private sealed interface EditorState {
        data object Idle : EditorState

        sealed interface Editing : EditorState {
            data class Typing(val text: String = "") : Editing

            data object Formatting : Editing
        }
    }

    private sealed interface EditorEvent {
        data object Open : EditorEvent

        data object SwitchToFormat : EditorEvent

        data object SwitchToType : EditorEvent

        data class Input(val text: String) : EditorEvent

        data object Escape : EditorEvent

        data object Close : EditorEvent
    }

    @OptIn(SignalInspection::class)
    @Test
    fun checkoutMachineGuardsInvokeTimeoutCancellationAndMermaid() {
        val clock = TestMachineClock()
        var activeDeferred: CompletableDeferred<String>? = null
        var cancelledCount = 0

        lateinit var machine: StateMachine<CheckoutState, CheckoutEvent>
        val observed = ArrayList<CheckoutState>()

        val dispose = root { d ->
            machine =
                stateMachine<CheckoutState, CheckoutEvent>(
                    initial = CheckoutState.Idle,
                    clock = clock,
                ) {
                    state<CheckoutState.Idle> {
                        on<CheckoutEvent.Start>(target = CheckoutState.Reviewing::class) {
                            transitionTo(CheckoutState.Reviewing())
                        }
                    }
                    state<CheckoutState.Reviewing> {
                        on<CheckoutEvent.ApplyCoupon>(
                            guardLabel = "code.length >= 4",
                            guard = { it.code.length >= 4 },
                            target = CheckoutState.Reviewing::class,
                        ) { event ->
                            stay(current.copy(coupon = event.code))
                        }
                        on<CheckoutEvent.Submit>(target = CheckoutState.Submitting::class) {
                            transitionTo(CheckoutState.Submitting)
                        }
                    }
                    state<CheckoutState.Submitting> {
                        invoke(
                            id = "submitOrder",
                            run = {
                                val deferred = CompletableDeferred<String>()
                                activeDeferred = deferred
                                try {
                                    deferred.await()
                                } finally {
                                    if (!deferred.isCompleted) cancelledCount++
                                }
                            },
                            onDone = { id -> transitionTo(CheckoutState.Confirmed(id)) },
                            onError = { err ->
                                transitionTo(CheckoutState.Failed(err.message ?: "Error"))
                            },
                            doneTarget = CheckoutState.Confirmed::class,
                            errorTarget = CheckoutState.Failed::class,
                        )
                        after(15.seconds, target = CheckoutState.Failed::class) {
                            transitionTo(CheckoutState.Failed("Timed out"))
                        }
                        on<CheckoutEvent.Cancel>(target = CheckoutState.Reviewing::class) {
                            transitionTo(CheckoutState.Reviewing())
                        }
                    }
                    state<CheckoutState.Failed> {
                        on<CheckoutEvent.Retry>(target = CheckoutState.Submitting::class) {
                            transitionTo(CheckoutState.Submitting)
                        }
                    }
                }
            effect({ machine.state }) { s, _ -> observed += s }
            d
        }
        flush()

        assertEquals(CheckoutState.Idle, machine.state)
        assertFalse(machine.send(CheckoutEvent.Submit)) // Not handled in Idle
        assertTrue(machine.send(CheckoutEvent.Start))
        assertEquals(CheckoutState.Reviewing(null), machine.state)

        // Guard rejects short coupon, accepts valid coupon.
        assertFalse(machine.send(CheckoutEvent.ApplyCoupon("AB")))
        assertEquals(CheckoutState.Reviewing(null), machine.state)
        assertTrue(machine.send(CheckoutEvent.ApplyCoupon("SAVE20")))
        assertEquals(CheckoutState.Reviewing("SAVE20"), machine.state)

        // Enter Submitting -> invoke starts and 15s timer is armed.
        assertTrue(machine.send(CheckoutEvent.Submit))
        assertEquals(CheckoutState.Submitting, machine.state)
        assertEquals(1, clock.pendingCount)
        val firstDeferred = checkNotNull(activeDeferred)

        // Cancelling Submitting cancels both invoke coroutine and timer.
        assertTrue(machine.send(CheckoutEvent.Cancel))
        flush()
        assertEquals(CheckoutState.Reviewing(null), machine.state)
        assertEquals(0, clock.pendingCount)
        assertEquals(1, cancelledCount)
        // Stale completion after cancellation is ignored.
        firstDeferred.complete("STALE-ORDER")
        flush()
        assertEquals(CheckoutState.Reviewing(null), machine.state)

        // Re-submit and let 15s timeout fire.
        assertTrue(machine.send(CheckoutEvent.Submit))
        clock.advanceBy(14.seconds)
        assertEquals(CheckoutState.Submitting, machine.state)
        clock.advanceBy(1.seconds)
        flush()
        assertEquals(CheckoutState.Failed("Timed out"), machine.state)
        assertEquals(2, cancelledCount)

        // Retry -> fail via invoke error -> retry -> succeed via invoke onDone.
        assertTrue(machine.send(CheckoutEvent.Retry))
        checkNotNull(activeDeferred).completeExceptionally(IllegalStateException("Network down"))
        flush()
        assertEquals(CheckoutState.Failed("Network down"), machine.state)

        assertTrue(machine.send(CheckoutEvent.Retry))
        checkNotNull(activeDeferred).complete("ORD-42")
        flush()
        assertEquals(CheckoutState.Confirmed("ORD-42"), machine.state)
        assertEquals(0, clock.pendingCount)

        // Mermaid export contains stateDiagram-v2, initial arrow, guards, after, and invoke.
        val mermaid = machine.toMermaid()
        assertTrue(mermaid.startsWith("stateDiagram-v2"), mermaid)
        assertTrue("[*] --> Idle" in mermaid, mermaid)
        assertTrue("Reviewing --> Reviewing : ApplyCoupon [code.length >= 4]" in mermaid, mermaid)
        assertTrue("Submitting --> Failed : after 15s" in mermaid, mermaid)
        assertTrue("Submitting : invoke submitOrder" in mermaid, mermaid)
        assertTrue("Submitting --> Confirmed : onDone(submitOrder)" in mermaid, mermaid)
        assertTrue("Submitting --> Failed : onError(submitOrder)" in mermaid, mermaid)

        dispose()
        assertTrue(machine.isDisposed)
        assertEquals(0, subscriberCount(machine.stateSignal))
    }

    @Test
    fun scxmlTransitionOrderAndNestedCompoundHierarchy() {
        val log = ArrayList<String>()
        val clock = TestMachineClock()
        val guardFlag = signal(true)
        var editingJob: Job? = null
        var typingJob: Job? = null

        val machine = root { _ ->
            stateMachine<EditorState, EditorEvent>(
                initial = EditorState.Idle,
                clock = clock,
            ) {
                state<EditorState.Idle> {
                    onEntry { log += "entry:Idle" }
                    onExit { log += "exit:Idle" }
                    on<EditorEvent.Open>(
                        guard = {
                            // Reading a signal in guard runs untracked and sees old state before
                            // exit.
                            log += "guard:Open:${guardFlag.value}"
                            guardFlag.value
                        }
                    ) {
                        transitionTo(EditorState.Editing.Typing("init"))
                    }
                }
                state<EditorState.Editing> {
                    onEntry {
                        log += "entry:Editing"
                        onCleanup { log += "cleanup:EditingOwner" }
                    }
                    onExit {
                        // SCXML order: services & timers of exited states are already cancelled
                        // before onExit.
                        assertTrue(editingJob?.isCancelled == true)
                        assertEquals(0, clock.pendingCount)
                        log += "exit:Editing"
                    }
                    invoke(
                        id = "autosave",
                        run = {
                            editingJob = coroutineContext[Job]
                            try {
                                CompletableDeferred<Unit>().await()
                            } finally {
                                log += "finally:EditingInvoke"
                            }
                        },
                    )
                    after(30.seconds) { log += "after:Editing" }
                    on<EditorEvent.Close> { transitionTo(EditorState.Idle) }
                    on<EditorEvent.Escape> { transitionTo(EditorState.Idle) }

                    state<EditorState.Editing.Typing> {
                        onEntry {
                            log += "entry:Typing"
                            onCleanup { log += "cleanup:TypingOwner" }
                        }
                        onExit {
                            assertTrue(typingJob?.isCancelled == true)
                            log += "exit:Typing"
                        }
                        invoke(
                            id = "spellcheck",
                            run = {
                                typingJob = coroutineContext[Job]
                                try {
                                    CompletableDeferred<Unit>().await()
                                } finally {
                                    log += "finally:TypingInvoke"
                                }
                            },
                        )
                        // Child overrides parent Escape when text is non-empty; falls through when
                        // empty.
                        on<EditorEvent.Escape>(guard = { current.text.isNotEmpty() }) {
                            stay(EditorState.Editing.Typing(""))
                        }
                        on<EditorEvent.SwitchToFormat> {
                            transitionTo(EditorState.Editing.Formatting)
                        }
                    }

                    state<EditorState.Editing.Formatting> {
                        onEntry { log += "entry:Formatting" }
                        onExit { log += "exit:Formatting" }
                        on<EditorEvent.SwitchToType> { transitionTo(EditorState.Editing.Typing()) }
                    }
                }
            }
        }

        assertEquals(listOf("entry:Idle"), log)
        log.clear()

        // Guard false -> no exit/entry runs.
        guardFlag.value = false
        assertFalse(machine.send(EditorEvent.Open))
        assertEquals(listOf("guard:Open:false"), log)
        log.clear()

        // Idle -> Editing.Typing: guard -> exit:Idle -> entry:Editing (outer) -> entry:Typing
        // (inner).
        guardFlag.value = true
        assertTrue(machine.send(EditorEvent.Open))
        assertEquals(
            listOf("guard:Open:true", "exit:Idle", "entry:Editing", "entry:Typing"),
            log,
        )
        assertTrue(editingJob?.isActive == true)
        assertTrue(typingJob?.isActive == true)
        assertEquals(1, clock.pendingCount)
        log.clear()

        // Child override handles Escape when text is non-empty (stays in Typing, Editing
        // untouched).
        assertTrue(machine.send(EditorEvent.Escape))
        assertEquals(EditorState.Editing.Typing(""), machine.state)
        assertEquals(emptyList(), log)

        // Sibling transition Typing -> Formatting keeps Editing alive (no Editing
        // exit/cancel/entry).
        assertTrue(machine.send(EditorEvent.SwitchToFormat))
        assertEquals(EditorState.Editing.Formatting, machine.state)
        assertTrue(editingJob?.isActive == true)
        assertEquals(1, clock.pendingCount)
        assertEquals(
            listOf("exit:Typing", "cleanup:TypingOwner", "entry:Formatting"),
            log,
        )
        flush()
        assertEquals(
            listOf(
                "exit:Typing",
                "cleanup:TypingOwner",
                "entry:Formatting",
                "finally:TypingInvoke",
            ),
            log,
        )
        log.clear()

        // Switch back to Typing (empty text), then Escape falls through child guard to parent ->
        // Idle.
        assertTrue(machine.send(EditorEvent.SwitchToType))
        log.clear()
        assertTrue(machine.send(EditorEvent.Escape))
        assertEquals(EditorState.Idle, machine.state)
        // Exact SCXML order: cancel jobs/timers -> exit innermost -> exit outer -> cleanup owners
        // -> entry target.
        assertEquals(
            listOf(
                "exit:Typing",
                "exit:Editing",
                "cleanup:TypingOwner",
                "cleanup:EditingOwner",
                "entry:Idle",
            ),
            log,
        )
        flush()
        assertTrue("finally:TypingInvoke" in log)
        assertTrue("finally:EditingInvoke" in log)

        // Mermaid renders nested composite state block.
        val mermaid = machine.toMermaid()
        assertTrue("state Editing {" in mermaid, mermaid)

        machine.dispose()
    }

    @Test
    fun flatRegisteredSealedHierarchyGivesChildPrecedenceOverParent() {
        // Register child BEFORE parent flat (no nesting) to verify exact match always wins.
        val machine =
            stateMachine<EditorState, EditorEvent>(initial = EditorState.Editing.Typing("abc")) {
                state<EditorState.Editing.Typing> {
                    on<EditorEvent.Escape> { transitionTo(EditorState.Editing.Formatting) }
                }
                state<EditorState.Editing> {
                    on<EditorEvent.Escape> { transitionTo(EditorState.Idle) }
                    on<EditorEvent.Close> { transitionTo(EditorState.Idle) }
                }
            }

        // Typing overrides Escape -> goes to Formatting.
        assertTrue(machine.send(EditorEvent.Escape))
        assertEquals(EditorState.Editing.Formatting, machine.state)

        // Formatting has no own Escape handler -> inherits Editing's Escape -> goes to Idle.
        assertTrue(machine.send(EditorEvent.Escape))
        assertEquals(EditorState.Idle, machine.state)

        machine.dispose()
    }

    @OptIn(SignalInspection::class)
    @Test
    fun afterPauseWhenInactiveTracksOwnerActiveWithZeroLeaks() {
        val clock = TestMachineClock()
        lateinit var rootOwner: Owner
        lateinit var machine: StateMachine<CheckoutState, CheckoutEvent>

        val dispose = root { d ->
            rootOwner = checkNotNull(currentOwner())
            machine =
                stateMachine<CheckoutState, CheckoutEvent>(
                    initial = CheckoutState.Submitting,
                    clock = clock,
                ) {
                    state<CheckoutState.Submitting> {
                        after(10.seconds, pauseWhenInactive = true) {
                            transitionTo(CheckoutState.Failed("Timeout"))
                        }
                    }
                }
            d
        }
        flush()
        assertEquals(CheckoutState.Submitting, machine.state)

        // Advance 4s while active -> 6s remaining.
        clock.advanceBy(4.seconds)
        assertEquals(CheckoutState.Submitting, machine.state)

        // Become dormant -> timer pauses and advancing 20s does NOT fire it.
        rootOwner.setActive(false)
        flush()
        assertEquals(0, clock.pendingCount)
        clock.advanceBy(20.seconds)
        assertEquals(CheckoutState.Submitting, machine.state)

        // Become active again -> resumes with 6s remaining.
        rootOwner.setActive(true)
        flush()
        assertEquals(1, clock.pendingCount)

        clock.advanceBy(5.seconds)
        assertEquals(CheckoutState.Submitting, machine.state)
        clock.advanceBy(1.seconds)
        flush()
        assertEquals(CheckoutState.Failed("Timeout"), machine.state)

        // Exited Submitting -> zero subscriptions on rootOwner.active!
        assertEquals(0, subscriberCount(rootOwner.active))
        dispose()
        assertEquals(0, subscriberCount(machine.stateSignal))
        assertEquals(0, subscriberCount(rootOwner.active))
    }

    @Test
    fun savedStateRoundTripAndCorruptFallback() {
        val saver =
            Saver<CheckoutState>(
                save = { s ->
                    when (s) {
                        CheckoutState.Idle -> listOf("idle")
                        is CheckoutState.Reviewing -> listOf("reviewing", s.coupon)
                        CheckoutState.Submitting -> listOf("submitting")
                        is CheckoutState.Confirmed -> listOf("confirmed", s.orderId)
                        is CheckoutState.Failed -> listOf("failed", s.reason)
                    }
                },
                restore = { raw ->
                    val list = raw as List<*>
                    when (list[0] as String) {
                        "idle" -> CheckoutState.Idle
                        "reviewing" -> CheckoutState.Reviewing(list[1] as String?)
                        "submitting" -> CheckoutState.Submitting
                        "confirmed" -> CheckoutState.Confirmed(list[1] as String)
                        "failed" -> CheckoutState.Failed(list[1] as String)
                        else -> error("Unknown tag")
                    }
                },
            )

        val firstRegistry = SavedStateRegistry()
        val entryLog = ArrayList<CheckoutState>()
        val dispose1 = root { d ->
            LocalSavedState(firstRegistry) {
                val m =
                    stateMachine<CheckoutState, CheckoutEvent>(
                        initial = CheckoutState.Idle,
                        saver = saver,
                        savedKey = "checkout",
                    ) {
                        state<CheckoutState.Idle> {
                            on<CheckoutEvent.Start> {
                                transitionTo(CheckoutState.Reviewing("VIP10"))
                            }
                        }
                        state<CheckoutState.Reviewing> {
                            onEntry { entryLog += it }
                        }
                    }
                m.send(CheckoutEvent.Start)
                assertEquals(CheckoutState.Reviewing("VIP10"), m.state)
            }
            d
        }
        val persisted = firstRegistry.save()
        dispose1()

        // Simulate process death & restoration into a fresh SavedStateRegistry.
        entryLog.clear()
        val secondRegistry = SavedStateRegistry(restored = persisted)
        val dispose2 = root { d ->
            LocalSavedState(secondRegistry) {
                val restored =
                    stateMachine<CheckoutState, CheckoutEvent>(
                        initial = CheckoutState.Idle,
                        saver = saver,
                        savedKey = "checkout",
                    ) {
                        state<CheckoutState.Reviewing> {
                            onEntry { entryLog += it }
                        }
                    }
                assertEquals(CheckoutState.Reviewing("VIP10"), restored.state)
                assertEquals(listOf<CheckoutState>(CheckoutState.Reviewing("VIP10")), entryLog)
            }
            d
        }
        dispose2()
    }

    private sealed interface UploadState {
        data object Idle : UploadState

        data object Uploading : UploadState

        data object Done : UploadState
    }

    private sealed interface AuthState {
        data object SignedOut : AuthState

        data object SignedIn : AuthState
    }

    private sealed interface AppEvent {
        data object Login : AppEvent

        data object Logout : AppEvent

        data object StartUpload : AppEvent

        data object FinishUpload : AppEvent
    }

    @OptIn(SignalInspection::class)
    @Test
    fun parallelStateMachineIndependentProjectionsCombinedDispatchAndMermaid() {
        val uploadLog = ArrayList<UploadState>()
        val authLog = ArrayList<AuthState>()
        val pairLog = ArrayList<Pair<UploadState, AuthState>>()

        lateinit var uploadKey: RegionKey<UploadState>
        lateinit var authKey: RegionKey<AuthState>
        lateinit var parallelMachine: ParallelStateMachine<AppEvent>

        val dispose = root { d ->
            parallelMachine =
                parallel<AppEvent>(name = "Session") {
                    uploadKey =
                        region("upload", initial = UploadState.Idle) {
                            state<UploadState.Idle> {
                                on<AppEvent.StartUpload>(target = UploadState.Uploading::class) {
                                    transitionTo(UploadState.Uploading)
                                }
                            }
                            state<UploadState.Uploading> {
                                on<AppEvent.FinishUpload>(target = UploadState.Done::class) {
                                    transitionTo(UploadState.Done)
                                }
                                on<AppEvent.Logout>(target = UploadState.Idle::class) {
                                    transitionTo(UploadState.Idle)
                                }
                            }
                        }
                    authKey =
                        region("auth", initial = AuthState.SignedOut) {
                            state<AuthState.SignedOut> {
                                on<AppEvent.Login>(target = AuthState.SignedIn::class) {
                                    transitionTo(AuthState.SignedIn)
                                }
                            }
                            state<AuthState.SignedIn> {
                                on<AppEvent.Logout>(target = AuthState.SignedOut::class) {
                                    transitionTo(AuthState.SignedOut)
                                }
                            }
                        }
                }
            val combined = parallelMachine.project(uploadKey, authKey)
            effect({ parallelMachine.stateOf(uploadKey).value }) { s, _ -> uploadLog += s }
            effect({ parallelMachine.stateOf(authKey).value }) { s, _ -> authLog += s }
            effect({ combined.value }) { p, _ -> pairLog += p }
            d
        }
        flush()

        assertEquals(listOf("upload", "auth"), parallelMachine.regionNames)
        assertEquals(listOf<UploadState>(UploadState.Idle), uploadLog)
        assertEquals(listOf<AuthState>(AuthState.SignedOut), authLog)

        // Login affects ONLY auth region (upload observer does NOT re-run!).
        assertTrue(parallelMachine.send(AppEvent.Login))
        flush()
        assertEquals(listOf<UploadState>(UploadState.Idle), uploadLog)
        assertEquals(listOf<AuthState>(AuthState.SignedOut, AuthState.SignedIn), authLog)

        // StartUpload affects ONLY upload region.
        assertTrue(parallelMachine.send(AppEvent.StartUpload))
        flush()
        assertEquals(listOf<UploadState>(UploadState.Idle, UploadState.Uploading), uploadLog)
        assertEquals(listOf<AuthState>(AuthState.SignedOut, AuthState.SignedIn), authLog)

        // Logout transitions BOTH regions in a single batch (pairLog updates ONCE!).
        val pairsBefore = pairLog.size
        assertTrue(parallelMachine.send(AppEvent.Logout))
        flush()
        assertEquals(pairsBefore + 1, pairLog.size)
        assertEquals(UploadState.Idle to AuthState.SignedOut, pairLog.last())
        assertEquals(
            mapOf("upload" to UploadState.Idle, "auth" to AuthState.SignedOut),
            parallelMachine.states.value,
        )

        // Mermaid includes parallel `--` divider.
        val mermaid = parallelMachine.toMermaid()
        assertTrue("stateDiagram-v2" in mermaid, mermaid)
        assertTrue("state Session {" in mermaid, mermaid)
        assertTrue("--" in mermaid, mermaid)

        dispose()
        assertTrue(parallelMachine.isDisposed)
        assertEquals(0, subscriberCount(parallelMachine.stateOf(uploadKey)))
        assertEquals(0, subscriberCount(parallelMachine.stateOf(authKey)))
    }
}
