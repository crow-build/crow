package crow.raven.ravens

import crow.agent.AgentClock
import crow.agent.AgentEvent
import crow.agent.AgentProfile
import crow.agent.AgentRunResult
import crow.agent.AgentRunStatus
import crow.agent.AgentTool
import crow.agent.AgentToolRegistry
import crow.agent.AlwaysAskCategory
import crow.agent.ApprovalKind
import crow.agent.CalendarBackend
import crow.agent.Capability
import crow.agent.ContactsBackend
import crow.agent.DeviceDataTools
import crow.agent.FileScopeStore
import crow.agent.FileTimerStore
import crow.agent.GrantDuration
import crow.agent.InboxEvent
import crow.agent.IntentBackend
import crow.agent.IntentTools
import crow.agent.InterAgentTools
import crow.agent.LocationBackend
import crow.agent.ModelErrorKind
import crow.agent.ModelProvider
import crow.agent.ModelStreamEvent
import crow.agent.NotificationBackend
import crow.agent.NotificationReadOutcome
import crow.agent.NotificationTools
import crow.agent.OpenRouterProvider
import crow.agent.OpenRouterWebSearch
import crow.agent.PendingApproval
import crow.agent.PhonePoolState
import crow.agent.PrivacyReceipt
import crow.agent.Provenance
import crow.agent.QuarantinedReader
import crow.agent.RavenRelay
import crow.agent.ScopeStore
import crow.agent.TaintSources
import crow.agent.TimerBudget
import crow.agent.TimerStore
import crow.agent.TimerTools
import crow.agent.ToolCallContext
import crow.agent.ToolExecutionResult
import crow.agent.ToolRisk
import crow.agent.VaultPlaceholders
import crow.agent.VaultStore
import crow.agent.WebSearchBackend
import crow.agent.WebSearchResult
import crow.agent.WebSearchTools
import crow.agent.WorkspaceTools
import crow.agent.android.AgentForegroundConfig
import crow.agent.android.AgentHost
import crow.agent.android.AgentHostEvent
import crow.agent.android.AgentRuntimeConfig
import crow.agent.android.AgentRuntimeFactory
import crow.agent.android.AgentToolCallState
import crow.agent.android.AgentToolCallStatus
import crow.agent.android.BiometricApprovalGate
import crow.agent.readImage
import crow.genui.GenUiPromptBuilder
import crow.genui.GenUiStandard
import crow.raven.backend.BackendModelProvider
import crow.raven.backend.ChatBackends
import crow.raven.backend.ChatRequest
import crow.raven.backend.FakeWebSearch
import crow.raven.backend.FalImageBackend
import crow.raven.backend.ImageEvent
import crow.raven.backend.ImageRequest
import crow.raven.conversation.AttachedScreenContext
import crow.raven.conversation.AttachedShareContext
import crow.raven.conversation.LiveMessage
import crow.raven.conversation.ReplyApproval
import crow.raven.conversation.ShareAttachments
import crow.raven.conversation.Turns
import crow.raven.conversation.events
import crow.raven.data.BackendMode
import crow.raven.data.ChatErrorKind
import crow.raven.data.ChatKeys
import crow.raven.data.ChatMessage
import crow.raven.data.ChatSettings
import crow.raven.data.Conversation
import crow.raven.data.ConversationRepository
import crow.raven.data.ImageStore
import crow.raven.data.MediaItem
import crow.raven.data.MessageRole
import crow.raven.data.MessageStatus
import crow.raven.data.ReplySource
import crow.raven.data.ReplyStep
import crow.raven.data.StepState
import crow.raven.safety.CapabilityMeta
import crow.runtime.ProcessHost
import crow.schema.JsonParser
import crow.schema.JsonValue
import crow.schema.ParseResult
import crow.schema.Schema
import crow.schema.Schemas
import crow.signals.Disposable
import crow.signals.Read
import crow.signals.Signal
import crow.signals.effect
import crow.signals.runWithOwner
import crow.signals.signal
import crow.store.ReactiveStore
import crow.system.BiometricAvailability
import crow.system.BiometricRequest
import crow.system.BiometricResult
import crow.system.ForegroundType
import crow.system.Importance
import crow.system.biometrics
import crow.system.notifications
import java.io.File
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Process-scoped app adapter bridging [AgentHost] (`crow-agent-android`) to Raven's conversations,
 * live bubbles, image tool, and foreground status notification (`RAVEN-R6.md` §§1–3).
 *
 * Subscribes to [AgentHost.onRunEvent] at [ProcessHost] scope **before** calling
 * [AgentHost.recoverOpenRuns] so recovered runs never miss events:
 * - Maps each run to one [ChatMessage] row tagged with [ChatMessage.runId], creating it on
 *   recovery if a process kill beat the initial save.
 * - On recovery after a kill, drops partial text that never reached `events.wal`, rebuilds durable
 *   [ReplyStep]s and prior logged turns, sets [LiveMessage.resuming] (`"Resuming…"`) until new
 *   deltas arrive, and streams into the same bubble.
 * - Drives live bubbles when a raven's conversation is open and persists settled runs to
 *   [ConversationRepository] + [ReactiveStore.flushDisk] off-screen so switching ravens, rotating,
 *   or closing the Activity never stops a raven run.
 * - Supplies an [AgentRuntimeFactory] reading settings, keys, workspace tools, and `generate_image`
 *   on [scope]'s thread before each wake-up enters [io].
 */
public class RavenReplies(
    private val process: ProcessHost,
    private val ravens: Ravens,
    private val repository: ConversationRepository,
    private val store: ReactiveStore,
    private val settings: ChatSettings,
    private val keys: ChatKeys,
    private val backends: ChatBackends,
    /** Where images are kept; `null` means ravens are never offered `generate_image`. */
    private val images: ImageStore?,
    private val scope: CoroutineScope = process.owner.coroutineScope,
    private val io: CoroutineContext = Dispatchers.IO,
    private val clock: () -> Long = System::currentTimeMillis,
    private val ids: () -> String = { UUID.randomUUID().toString() },
    /** The model provider for each backend mode; tests pass a scripted one. */
    providers: ((BackendMode) -> ModelProvider)? = null,
    /** Whether to scan and recover open runs immediately at construction time. */
    recoverOnStart: Boolean = true,
    /** Durable timer store shared by `TimerTools` and `RavenTimers` (`RAVEN-R6.md` §4). */
    public val timerStore: TimerStore =
        FileTimerStore(
            directory = ravens.directory,
            clock =
                object : AgentClock {
                    override fun nowMillis(): Long = clock()
                },
        ),
    /** Durable per-raven capability scope store (`files/raven/scopes.json`, `RAVEN-R7.md` §2). */
    public val scopeStore: ScopeStore = FileScopeStore(RavenScopes.file(process, ravens)),
    /** Live device phone-pool provider (`RAVEN-R7.md` §2). */
    private val phonePool: () -> PhonePoolState = { PhonePoolState.Default },
    /** Extra tools appended to every raven's registry (used by tests to exercise custom tools). */
    private val extraTools: List<AgentTool<*>> = emptyList(),
    /** Optional encrypted vault store revoked automatically when [AgentHost.forget] deletes a raven. */
    private val vaultStore: VaultStore? = null,
    /** Opens other apps for the intent tools (`RAVEN-R8.md` §5); `null` offers ravens none. */
    private val intents: IntentBackend? = null,
    /**
     * Reactive device phone-pool state (`RAVEN-R8.md` §6.2). When provided, used as the live
     * [AgentHost] phone-pool source and watched on [process]'s owner so pending
     * [ApprovalKind.PhonePoolMissing] approvals resolve automatically once all missing
     * capabilities enter the pool.
     */
    private val phonePoolState: Read<PhonePoolState>? = null,
    /** An app's name by its package, for saying where something came from; `null` when unknown. */
    private val appName: (packageName: String) -> String? = { null },
    /** Reads the device's location for `DeviceDataTools` (`RAVEN-R8.md` §6.1). */
    private val location: LocationBackend? = null,
    /** Searches device contacts for `DeviceDataTools` (`RAVEN-R8.md` §6.1). */
    private val contacts: ContactsBackend? = null,
    /** Lists device calendar events for `DeviceDataTools` (`RAVEN-R8.md` §6.1). */
    private val calendar: CalendarBackend? = null,
    /** Reads and replies to allow-listed phone notifications (`RAVEN-R8.md` §3); `null` offers none. */
    private val notificationBackend: NotificationBackend? = null,
    /** Whether a model takes pictures; one that doesn't is told a picture was there instead. */
    private val seesPictures: (modelId: String) -> Boolean = { true },
    /** Searches the web for `web_search`, per backend mode and model; tests pass a scripted one. */
    webSearches: ((BackendMode, modelId: String) -> WebSearchBackend)? = null,
) : AutoCloseable {

    private val effectivePhonePool: () -> PhonePoolState =
        if (phonePoolState != null) ({ phonePoolState.peek() }) else phonePool

    private val providerFor: (BackendMode) -> ModelProvider =
        providers
            ?: run {
                val openRouter = OpenRouterProvider({ keys.openRouter.getKey() })
                val fake = BackendModelProvider(backends.fakeChat)
                ({ mode -> if (mode == BackendMode.Fake) fake else openRouter })
            }

    private val webSearchFor: (BackendMode, String) -> WebSearchBackend =
        webSearches
            ?: { mode, model ->
                if (mode == BackendMode.Fake) FakeWebSearch(model)
                else OpenRouterWebSearch({ keys.openRouter.getKey() }, model)
            }

    private val scopeDispatcher: CoroutineContext =
        scope.coroutineContext[ContinuationInterceptor] ?: EmptyCoroutineContext

    /** Per-raven live or paused run bubble; touched only on [scope]'s thread. */
    private val bubbles = HashMap<String, RunBubble>()

    /** Per-raven running/waiting indicator for the open conversation's composer. */
    private val runningSignals = HashMap<String, Signal<Boolean>>()

    /** Ravens whose context was cleared by [startFresh] since the person's last user message. */
    private val clearedAfterLastUser = HashSet<String>()

    /**
     * The run each raven is logging, for events without a runId field. Set by a logged `RunStarted`
     * only: a resumed run never takes a timer pill, since what led it was logged before the kill.
     */
    private val activeLoggedRunId = HashMap<String, String>()

    /**
     * Bubbles already marked [MessageStatus.Stopped] by [stop], waiting for [AgentEvent.RunStopped]
     * to report whether the stopped run had read outside content.
     */
    private val stoppingBubbles = HashMap<String, RunBubble>()

    private var attachedConversationId: String? = null
    private var onAttachedMessage: ((LiveMessage) -> Unit)? = null
    private var onDroppedMessage: ((String) -> Unit)? = null
    @Volatile private var debugBiometricEnabled: Boolean = false

    /**
     * Enables the debug-only biometric check tool (`RAVEN-R7.md` §8) for offline emulator runs
     * driven by `raven-debug://run?biometric=1`. Ignored outside debug builds.
     */
    internal fun enableDebugBiometricTool() {
        if (process.isDebug) debugBiometricEnabled = true
    }

    /** In-process biometric/screen-lock proof gate shared with [host] (`RAVEN-R7.md` §5). */
    public val biometricGate: BiometricApprovalGate =
        BiometricApprovalGate(
            biometrics = process.biometrics,
            clock =
                object : AgentClock {
                    override fun nowMillis(): Long = clock()
                },
        )

    /** Live biometric / screen-lock capability of this device, updated on foreground return. */
    public val biometricAvailability: Read<BiometricAvailability>
        get() = process.biometrics.availability

    /** Opens Android's security settings so the person can set a screen lock (`RAVEN-R7.md` §5). */
    public fun openSecuritySettings(): Boolean = process.biometrics.openSecuritySettings()

    /** Generic Android agent runtime host owned by this process-scoped adapter. */
    public val host: AgentHost

    private val unsubscribeEvents: () -> Unit
    private var ravensScopesDisposable: Disposable? = null
    private var phonePoolDisposable: Disposable? = null
    @Volatile private var closed: Boolean = false

    init {
        process.notifications.channel(
            id = STATUS_CHANNEL_ID,
            name = "Working ravens",
            importance = Importance.Low,
            description = "Shows when a raven is actively working in the background",
        )
        val foregroundConfig =
            AgentForegroundConfig(
                channelId = STATUS_CHANNEL_ID,
                notificationId = STATUS_CHANNEL_ID,
                title = "Raven",
                type = ForegroundType.SpecialUse,
                formatText = ::formatWorkingText,
            )
        host =
            AgentHost(
                process = process,
                directory = ravens.directory,
                factory = AgentRuntimeFactory(::createRuntimeConfig),
                scope = scope,
                io = io,
                clock =
                    object : AgentClock {
                        override fun nowMillis(): Long = clock()
                    },
                foreground = foregroundConfig,
                scopeStore = scopeStore,
                phonePool = effectivePhonePool,
                approvalProofs = biometricGate,
                vaultStore = vaultStore,
                sensitiveFilterMode = settings::sensitiveFilterMode,
            )
        // Migrate existing ravens and seed newly created ones with Simple defaults on IO.
        if (!process.owner.isDisposed) {
            ravensScopesDisposable =
                runWithOwner(process.owner) {
                    effect({ ravens.list.value }) { profiles, _ ->
                        if (!closed) {
                            seedScopesAsync(profiles)
                        }
                    }
                }
            if (phonePoolState != null) {
                phonePoolDisposable =
                    runWithOwner(process.owner) {
                        effect({ phonePoolState.value }) { pool, _ ->
                            if (!closed) {
                                autoResolvePhonePoolApprovals(pool)
                            }
                        }
                    }
            }
        } else {
            seedScopesAsync(ravens.list.peek())
        }
        // Subscribe BEFORE recoverOpenRuns() so no resumed run's events go unseen (RAVEN-R6.md §1).
        unsubscribeEvents = host.onRunEvent(::onHostEvent)
        if (recoverOnStart) {
            host.recoverOpenRuns()
        }
    }

    private fun seedScopesAsync(profiles: List<AgentProfile>) {
        if (profiles.isEmpty() || closed) return
        val snapshot = profiles.toList()
        scope.launch(io) {
            for (profile in snapshot) {
                if (closed) return@launch
                RavenScopes.ensureDefaults(scopeStore, profile)
            }
        }
    }

    /**
     * Reactive `true` while [conversationId]'s raven has an active or approval-paused run.
     * Returns a constant `false` signal for non-raven conversations.
     */
    public fun isRunning(conversationId: String): Read<Boolean> {
        val ravenId = Ravens.ravenIdOf(conversationId) ?: return IDLE_SIGNAL
        return runningSignal(ravenId)
    }

    /** Returns the active or approval-paused [LiveMessage] for [conversationId], if any. */
    public fun activeMessage(conversationId: String): LiveMessage? {
        val ravenId = Ravens.ravenIdOf(conversationId) ?: return null
        return bubbles[ravenId]?.message
    }

    /**
     * Loads every durable [PrivacyReceipt] recorded for [runId] in [conversationId] off the main
     * thread (`RAVEN-R7.md` §7).
     */
    public suspend fun readReceipts(conversationId: String, runId: String): List<PrivacyReceipt> {
        val ravenId = Ravens.ravenIdOf(conversationId) ?: return emptyList()
        return host.readReceipts(ravenId, runId)
    }

    /**
     * Attaches the currently visible raven [conversationId] so newly opened, recovered, or settled
     * bubbles update [onLiveMessage] immediately without stopping other ravens, and an unsaved
     * pending bubble that a resumed run made redundant leaves the screen through [onDropped].
     */
    public fun attach(
        conversationId: String,
        onLiveMessage: (LiveMessage) -> Unit,
        onDropped: (messageId: String) -> Unit,
    ) {
        attachedConversationId = conversationId
        onAttachedMessage = onLiveMessage
        onDroppedMessage = onDropped
    }

    /** Detaches the UI view without stopping any running raven. */
    public fun detach() {
        attachedConversationId = null
        onAttachedMessage = null
        onDroppedMessage = null
    }

    /**
     * Sends [user] to [conversationId]'s raven:
     * - When the raven already has an active run, steers that run by durably enqueuing
     *   [InboxEvent.UserMessage] into [AgentHost] (without creating a duplicate bubble).
     * - Otherwise opens a live streaming bubble and enqueues [user] (plus any earlier user
     *   messages that failed preflight before reaching the raven).
     */
    public fun sendUserMessage(
        conversationId: String,
        user: LiveMessage,
        history: List<LiveMessage>,
        attachedScreen: AttachedScreenContext? = null,
        attachedShare: AttachedShareContext? = null,
        includeUserMessage: Boolean = true,
        provenance: Provenance = Provenance.Trusted,
    ) {
        val ravenId = Ravens.ravenIdOf(conversationId) ?: return
        val existingBubble = bubbles[ravenId]
        val screenEvent = attachedScreen?.toExternalEvent(createdAtMillis = user.createdAtMs)
        val shareEvent = attachedShare?.takeIf { it.hasContent }?.toExternalEvent(createdAtMillis = user.createdAtMs)
        if (existingBubble != null) {
            // Mid-run steering (RAVEN-R6.md §2): keep the active bubble and enqueue into inbox.wal.
            // When screen or share context is attached, enqueue untrusted events before the paired
            // user message atomically so mid-run draining holds them together for the next run
            // (`RAVEN-R8.md` §4.3, `SHARE-TARGETS.md` §7).
            clearedAfterLastUser.remove(ravenId)
            val batch =
                buildList(3) {
                    if (screenEvent != null) add(screenEvent)
                    if (shareEvent != null) add(shareEvent)
                    if (includeUserMessage) {
                        add(
                            InboxEvent.UserMessage(
                                id = user.id,
                                text = user.text.peek(),
                                provenance = provenance,
                                createdAtMillis = user.createdAtMs,
                            )
                        )
                    }
                }
            if (batch.isEmpty()) return
            host.enqueue(
                agentId = ravenId,
                events = batch,
                wake = true,
                canStartForeground = process.isForeground.peek(),
                interactive = true,
            )
            return
        }

        if (!preflightOrFail(ravenId, conversationId, afterMs = user.createdAtMs)) return

        val reply = openPendingBubble(ravenId, conversationId, afterMs = user.createdAtMs)
        clearedAfterLastUser.remove(ravenId)
        enqueueUnsentUserMessages(
            ravenId = ravenId,
            history = history,
            latest = user,
            screenEvent = screenEvent,
            shareEvent = shareEvent,
            includeLatestUserMessage = includeUserMessage,
            latestProvenance = provenance,
        )
        notifyAttached(reply)
    }

    /**
     * The person tapped a card button in [conversationId] that runs [toolName] with
     * [argumentsJson] (`RAVEN-R10.md` R10e): the raven settles it like a call its model made (R7's
     * approvals; a [tainted] card always asks, naming [taintSources]) and then answers. Joins the
     * active run, or opens a reply for a new one.
     */
    public fun callTool(
        conversationId: String,
        toolName: String,
        argumentsJson: String,
        tainted: Boolean,
        taintSources: List<String>,
    ) {
        val ravenId = Ravens.ravenIdOf(conversationId) ?: return
        val now = clock()
        val reply =
            if (bubbles[ravenId] == null) {
                if (!preflightOrFail(ravenId, conversationId, afterMs = now)) return
                openPendingBubble(ravenId, conversationId, afterMs = now)
            } else {
                null
            }
        host.enqueue(
            agentId = ravenId,
            event =
                InboxEvent.UiToolRequest(
                    id = ids(),
                    toolName = toolName,
                    argumentsJson = argumentsJson,
                    uiTainted = tainted,
                    taintSources = taintSources,
                    createdAtMillis = now,
                ),
            wake = true,
            canStartForeground = process.isForeground.peek(),
            interactive = true,
        )
        if (reply != null) notifyAttached(reply)
    }

    /**
     * Retries the deleted failed/stopped/refused assistant reply (which had [deletedRunId]) in
     * [conversationId] after [history].
     */
    public fun retry(
        conversationId: String,
        deletedRunId: String?,
        history: List<LiveMessage>,
    ) {
        val ravenId = Ravens.ravenIdOf(conversationId) ?: return
        if (bubbles[ravenId] != null) return
        val afterMs = history.lastOrNull()?.createdAtMs ?: clock()
        if (!preflightOrFail(ravenId, conversationId, afterMs = afterMs)) return

        val reply = openPendingBubble(ravenId, conversationId, afterMs = afterMs)
        val wasCleared = clearedAfterLastUser.remove(ravenId)
        val lastUser = history.lastOrNull { it.role == MessageRole.User }
        val canFg = process.isForeground.peek()

        when {
            deletedRunId != null && !wasCleared -> {
                host.enqueue(
                    agentId = ravenId,
                    event =
                        InboxEvent.ExternalEvent(
                            id = ids(),
                            source = "app",
                            text = RETRY_NOTE,
                            provenance = Provenance.Trusted,
                            createdAtMillis = clock(),
                        ),
                    wake = true,
                    canStartForeground = canFg,
                    interactive = true,
                )
            }
            wasCleared && lastUser != null -> {
                host.enqueue(
                    agentId = ravenId,
                    event =
                        InboxEvent.UserMessage(
                            id = ids(),
                            text = lastUser.text.peek(),
                            provenance = Provenance.Trusted,
                            createdAtMillis = clock(),
                        ),
                    wake = true,
                    canStartForeground = canFg,
                )
            }
            lastUser != null -> enqueueUnsentUserMessages(ravenId, history = history, latest = lastUser)
            else -> {
                endBubbleInProgress(bubbles.remove(ravenId) ?: RunBubble(ravenId, reply))
                runningSignal(ravenId).value = false
                reply.fail(ChatErrorKind.InvalidRequest, "Nothing to send yet.")
                persistMessage(reply, flush = true)
            }
        }
        notifyAttached(reply)
    }

    /** Stops [conversationId]'s active or paused raven run without blocking the caller thread. */
    public fun stop(conversationId: String) {
        val ravenId = Ravens.ravenIdOf(conversationId) ?: return
        val bubble = bubbles.remove(ravenId)
        if (bubble != null) {
            if (bubble.fromImageSplit && !bubble.message.hasVisibleContent()) {
                dropEmptyBubble(ravenId, bubble, clearRunning = false)
            } else {
                stoppingBubbles[ravenId] = bubble
                finishThinking(bubble)
                endBubbleInProgress(bubble)
                if (bubble.message.status.peek() == MessageStatus.Streaming) {
                    bubble.message.status.value = MessageStatus.Stopped
                }
                persistMessage(bubble.message, flush = true)
            }
        }
        runningSignal(ravenId).value = false
        host.stop(ravenId)
    }

    /**
     * Answers the pending approval shown on [conversationId]'s paused raven run.
     *
     * [grantDuration] is forwarded into [InboxEvent.ApprovalDecision] when [approved] is `true`
     * (tainted runs and always-ask tools still refuse non-[GrantDuration.Once] durations in
     * `AgentRunner` at the harness level; `RAVEN-R7.md` §2). When the pending approval requires
     * biometrics (`RAVEN-R7.md` §5), approving opens the system biometric or screen-lock prompt
     * through [biometricGate] and enqueues a `GrantDuration.Once` decision only after the person
     * passes it; cancelling or failing leaves the approval pending.
     */
    public fun answer(
        conversationId: String,
        approved: Boolean,
        grantDuration: GrantDuration = GrantDuration.Once,
    ) {
        val ravenId = Ravens.ravenIdOf(conversationId) ?: return
        val bubble = bubbles[ravenId] ?: return
        val pending = bubble.pendingApproval ?: return
        if (!approved || !pending.requiresBiometrics || pending.kind == ApprovalKind.PhonePoolMissing) {
            bubble.confirmingJob?.cancel()
            bubble.confirmingJob = null
            bubble.approvalLookupJob?.cancel()
            bubble.approvalLookupJob = null
            bubble.pendingApproval = null
            bubble.message.approval.value = null
            host.enqueue(
                agentId = ravenId,
                event =
                    InboxEvent.ApprovalDecision(
                        approvalId = pending.approvalId,
                        approved = approved,
                        grantDuration = if (approved) grantDuration else GrantDuration.Once,
                        createdAtMillis = clock(),
                    ),
                wake = true,
                canStartForeground = process.isForeground.peek(),
            )
            return
        }
        if (bubble.confirmingJob?.isActive == true) return
        val current = bubble.message.approval.peek() ?: approvalFor(pending, ravenNames = currentRavenNames(), appName = appName)
        bubble.message.approval.value = current.copy(confirming = true, feedback = null)
        val request =
            BiometricRequest(
                title = current.title,
                subtitle = current.summary.takeIf { it.isNotBlank() },
                allowDeviceCredential = true,
            )
        bubble.confirmingJob =
            scope.launch {
                val myJob = coroutineContext[Job]
                val result =
                    try {
                        biometricGate.confirm(ravenId, pending, request)
                    } finally {
                        if (bubble.confirmingJob === myJob) {
                            bubble.confirmingJob = null
                        }
                    }
                if (
                    closed ||
                        bubbles[ravenId] !== bubble ||
                        bubble.pendingApproval?.approvalId != pending.approvalId
                ) {
                    return@launch
                }
                when (result) {
                    BiometricResult.Authenticated -> {
                        bubble.approvalLookupJob?.cancel()
                        bubble.approvalLookupJob = null
                        bubble.pendingApproval = null
                        bubble.message.approval.value = null
                        host.enqueue(
                            agentId = ravenId,
                            event =
                                InboxEvent.ApprovalDecision(
                                    approvalId = pending.approvalId,
                                    approved = true,
                                    grantDuration = GrantDuration.Once,
                                    createdAtMillis = clock(),
                                ),
                            wake = true,
                            canStartForeground = process.isForeground.peek(),
                        )
                    }
                    BiometricResult.Cancelled -> {
                        bubble.message.approval.value =
                            bubble.message.approval.peek()?.copy(confirming = false, feedback = null)
                    }
                    is BiometricResult.Unavailable -> {
                        bubble.message.approval.value =
                            bubble.message.approval
                                .peek()
                                ?.copy(confirming = false, feedback = result.message)
                    }
                    is BiometricResult.Error -> {
                        bubble.message.approval.value =
                            bubble.message.approval
                                .peek()
                                ?.copy(confirming = false, feedback = result.message)
                    }
                }
            }
    }

    /**
     * Stops any active or paused run for [conversationId]'s raven and appends
     * [AgentEvent.ContextCleared] in strict queue order (`RAVEN-R5C.md` §3.2).
     */
    public fun startFresh(conversationId: String) {
        val ravenId = Ravens.ravenIdOf(conversationId) ?: return
        val bubble = bubbles.remove(ravenId)
        if (bubble != null) {
            if (bubble.fromImageSplit && !bubble.message.hasVisibleContent()) {
                dropEmptyBubble(ravenId, bubble, clearRunning = false)
            } else {
                stoppingBubbles[ravenId] = bubble
                finishThinking(bubble)
                endBubbleInProgress(bubble)
                if (bubble.message.status.peek() == MessageStatus.Streaming) {
                    bubble.message.status.value = MessageStatus.Stopped
                }
                persistMessage(bubble.message, flush = true)
            }
        }
        runningSignal(ravenId).value = false
        clearedAfterLastUser += ravenId
        host.startFresh(ravenId)
    }

    /**
     * Drains and closes [conversationId]'s raven slot in [AgentHost], then invokes [then] on the
     * host's I/O context so deleting the raven's folder never races with WAL/inbox handles.
     */
    public fun forget(conversationId: String, then: () -> Unit = {}) {
        val ravenId = Ravens.ravenIdOf(conversationId)
        if (ravenId == null) {
            then()
            return
        }
        bubbles.remove(ravenId)?.let { removed ->
            removed.confirmingJob?.cancel()
            removed.approvalLookupJob?.cancel()
        }
        clearedAfterLastUser.remove(ravenId)
        activeLoggedRunId.remove(ravenId)
        stoppingBubbles.remove(ravenId)
        runningSignal(ravenId).value = false
        host.forget(ravenId, then)
    }

    /**
     * Unsubscribes from [AgentHost] and closes it without turning uninterrupted runs into
     * [AgentEvent.RunStopped] so they remain resumable on restart.
     */
    override fun close() {
        closed = true
        ravensScopesDisposable?.dispose()
        ravensScopesDisposable = null
        phonePoolDisposable?.dispose()
        phonePoolDisposable = null
        unsubscribeEvents()
        detach()
        for (bubble in bubbles.values) {
            bubble.confirmingJob?.cancel()
            bubble.approvalLookupJob?.cancel()
        }
        bubbles.clear()
        activeLoggedRunId.clear()
        host.close()
    }

    // --- AgentHost event handling (always on scope's thread) --------------------------------------

    private fun onHostEvent(ravenId: String, event: AgentHostEvent) {
        when (event) {
            is AgentHostEvent.RunStarted -> onRunStarted(ravenId, event)
            is AgentHostEvent.Stream -> onStream(ravenId, event)
            is AgentHostEvent.Logged -> onLogged(ravenId, event.event)
            is AgentHostEvent.RunSettled -> onRunSettled(ravenId, event.result)
            is AgentHostEvent.Error -> onError(ravenId, event.error)
            is AgentHostEvent.WakeDeferred -> Unit
        }
    }

    private fun onRunStarted(ravenId: String, event: AgentHostEvent.RunStarted) {
        val live = host.observe(ravenId).peek()
        val conversationId = Ravens.conversationId(ravenId)
        val bubble = obtainBubbleForRun(ravenId, conversationId, event.runId)
        bubble.runId = event.runId
        bubble.message.runId.value = event.runId
        runningSignal(ravenId).value = true

        if (live?.resuming == true) {
            // Recovery after a kill (RAVEN-R6.md §2): drop partial text that never reached
            // events.wal, keep durable prior logged turns, rebuild durable steps, and show
            // "Resuming…" until new deltas arrive.
            val prior = priorRunBubbles(conversationId, event.runId, excludeId = bubble.message.id)
            val ownText = stripPriorBubbleText(live.streamingText, prior)
            bubble.message.text.value = ownText
            bubble.message.thinking.value = ""
            bubble.message.thinkingDurationSeconds.value = null
            bubble.thinkingStartedAtMs = null
            bubble.newTurn = ownText.isNotEmpty()
            bubble.message.steps.value =
                keepResults(
                    rebuildStepsForBubble(live.toolCalls, prior, currentRavenNames()),
                    bubble.message.steps.peek(),
                )
            bubble.confirmingJob?.cancel()
            bubble.confirmingJob = null
            bubble.approvalLookupJob?.cancel()
            bubble.approvalLookupJob = null
            bubble.message.approval.value = null
            bubble.pendingApproval = null
            bubble.message.errorKind.value = null
            bubble.message.errorMessage.value = null
            bubble.message.status.value = MessageStatus.Streaming
            bubble.message.resuming.value = true
        } else if (event.resumed) {
            // Waking from WaitingForApproval.
            bubble.message.status.value = MessageStatus.Streaming
            bubble.message.resuming.value = false
            bubble.confirmingJob?.cancel()
            bubble.confirmingJob = null
            bubble.approvalLookupJob?.cancel()
            bubble.approvalLookupJob = null
            bubble.message.approval.value = null
            bubble.pendingApproval = null
            if (live != null) {
                val prior = priorRunBubbles(conversationId, event.runId, excludeId = bubble.message.id)
                if (live.toolCalls.isNotEmpty()) {
                    bubble.message.steps.value =
                        keepResults(
                            rebuildStepsForBubble(live.toolCalls, prior, currentRavenNames()),
                            bubble.message.steps.peek(),
                        )
                }
                if (bubble.message.text.peek().isEmpty() && live.streamingText.isNotEmpty()) {
                    val ownText = stripPriorBubbleText(live.streamingText, prior)
                    if (ownText.isNotEmpty()) {
                        bubble.message.text.value = ownText
                        bubble.newTurn = true
                    }
                }
            }
        } else {
            bubble.message.status.value = MessageStatus.Streaming
            bubble.message.resuming.value = false
        }

        // Persist the Streaming bubble tagged with runId as soon as the run opens (RAVEN-R6.md §2).
        persistMessage(bubble.message, flush = false)
        notifyAttached(bubble.message)
    }

    /**
     * [ravenId]'s bubble when it shows [runId]. A bubble binds to its run at [onRunStarted]; one
     * opened after a Stop isn't bound yet while the stopped run winds down, and that run's last
     * text, steps and settle must not land in it.
     */
    private fun bubbleForRun(ravenId: String, runId: String?): RunBubble? {
        val bubble = bubbles[ravenId] ?: return null
        return bubble.takeIf { it.runId != null && it.runId == runId }
    }

    private fun onStream(ravenId: String, event: AgentHostEvent.Stream) {
        val bubble = bubbleForRun(ravenId, event.runId) ?: return
        val reply = bubble.message
        when (val streamEvent = event.event) {
            is ModelStreamEvent.ReasoningDelta -> {
                if (streamEvent.text.isNotEmpty()) {
                    reply.resuming.value = false
                    if (bubble.thinkingStartedAtMs == null) bubble.thinkingStartedAtMs = clock()
                    reply.thinking.value += streamEvent.text
                }
            }
            is ModelStreamEvent.TextDelta -> {
                if (streamEvent.text.isNotEmpty()) {
                    reply.resuming.value = false
                    finishThinking(bubble)
                    // A reply written across tool calls reads as paragraphs, not one run-on line.
                    if (bubble.newTurn && reply.text.peek().isNotEmpty()) reply.text.value += "\n\n"
                    bubble.newTurn = false
                    reply.text.value += streamEvent.text
                }
            }
            is ModelStreamEvent.Completed -> {
                finishThinking(bubble)
                bubble.newTurn = true
            }
        }
    }

    private fun onLogged(ravenId: String, event: AgentEvent) {
        when (event) {
            is AgentEvent.RunStarted -> {
                activeLoggedRunId[ravenId] = event.runId
                return
            }
            is AgentEvent.RunFinished,
            is AgentEvent.RunFailed -> {
                activeLoggedRunId.remove(ravenId)
                return
            }
            is AgentEvent.RunStopped -> {
                // A stopped tainted reply never logs AssistantMessage; keep its taint on the card.
                val stopped =
                    bubbleForRun(ravenId, event.runId)
                        ?: stoppingBubbles[ravenId]
                            ?.takeIf { it.runId == null || it.runId == event.runId }
                            ?.also { stoppingBubbles.remove(ravenId) }
                // A stopped reply deleted meanwhile (Retry, or the person deleting it) stays deleted.
                if (event.tainted && stopped != null && repository.messages.byId(stopped.message.id) != null) {
                    applyTaint(stopped.message, event.taintSources, flush = true)
                }
                activeLoggedRunId.remove(ravenId)
                return
            }
            is AgentEvent.UserMessage -> {
                val bubble = bubbleForRun(ravenId, activeLoggedRunId[ravenId]) ?: return
                if (bubble.firstInboxSeen && bubble.message.hasVisibleContent()) {
                    // Only the person steers a run: messages from other ravens wait for the next
                    // run, so they never reach this split.
                    splitRunBubble(ravenId, bubble, fromImageSplit = false)
                } else if (bubble.firstInboxSeen) {
                    // An empty continuation bubble opened before the steering message was saved
                    // would sit above it; drop it and reopen below the user message.
                    val convId = bubble.message.conversationId
                    val runId = bubble.runId
                    if (runId != null && repository.loadMessages(convId).lastOrNull()?.id != bubble.message.id) {
                        val tainted = bubble.message.tainted.peek()
                        val sources = bubble.message.taintSources.peek()
                        dropEmptyBubble(ravenId, bubble, clearRunning = false)
                        openContinuationBubble(
                            ravenId = ravenId,
                            conversationId = convId,
                            runId = runId,
                            tainted = tainted,
                            taintSources = sources,
                            fromImageSplit = false,
                        )
                    } else {
                        bubble.fromImageSplit = false
                    }
                } else {
                    bubble.firstInboxSeen = true
                    // A message from another raven labels the reply it starts (`RAVEN-R8.md` §7).
                    val senderId =
                        event.source
                            ?.takeIf { it.startsWith(TaintSources.PREFIX_RAVEN) }
                            ?.removePrefix(TaintSources.PREFIX_RAVEN)
                            ?.trim()
                            ?.takeIf { it.isNotEmpty() }
                    if (senderId != null) {
                        val label = currentRavenNames()[senderId]?.takeIf { it.isNotBlank() } ?: senderId
                        bubble.message.senderLabel.value = label
                        persistMessage(bubble.message, flush = false)
                    }
                }
                return
            }
            is AgentEvent.SystemNote -> {
                val bubble = bubbleForRun(ravenId, activeLoggedRunId[ravenId]) ?: return
                if (!bubble.firstInboxSeen) {
                    bubble.firstInboxSeen = true
                    if (TimerBudget.parseTimerIdFromDedupKey(event.id) != null) {
                        val label = parseTimerLabel(event.text)
                        if (label != null) {
                            bubble.message.timerLabel.value = label
                            persistMessage(bubble.message, flush = false)
                        }
                    }
                }
                return
            }
            is AgentEvent.AssistantMessage -> {
                val bubble = bubbleForRun(ravenId, event.runId) ?: return
                bubble.firstInboxSeen = true
                // One tainted turn taints the reply: its text, and any card in it, may carry what
                // the outside content said (`RAVEN-R10.md` §5). Saved with the message.
                if (event.tainted) {
                    applyTaint(bubble.message, event.taintSources)
                }
                return
            }
            is AgentEvent.ToolCallRequested -> {
                val bubble = bubbleForRun(ravenId, event.runId) ?: return
                val reply = bubble.message
                if (event.toolName != IMAGE_TOOL) {
                    val existing = reply.steps.peek()
                    if (existing.none { it.callId == event.callId }) {
                        reply.steps.value =
                            existing +
                                ReplyStep(
                                    stepTitle(event.toolName, event.argumentsJson, currentRavenNames()),
                                    StepState.Running,
                                    event.callId,
                                )
                    }
                }
            }
            is AgentEvent.ToolResult -> {
                val bubble = bubbleForRun(ravenId, event.runId) ?: return
                val reply = bubble.message
                val steps = reply.steps.peek()
                val idx =
                    steps.indexOfLast {
                        it.callId == event.callId && it.state == StepState.Running
                    }
                if (idx >= 0) {
                    val state = if (event.isError) StepState.Failed else StepState.Done
                    val found =
                        if (event.isError || event.toolName != WebSearchTools.TOOL_WEB_SEARCH) null
                        else WebSearchTools.parseOutput(event.output)
                    reply.steps.value =
                        steps.toMutableList().also {
                            it[idx] =
                                it[idx].copy(
                                    state = state,
                                    detail = found?.let(::searchDetail).orEmpty(),
                                    sources = found?.sources.orEmpty().map { page -> ReplySource(page.title, page.url) },
                                )
                        }
                    // Its links are on screen from here, so they confirm like any outside link even
                    // if the reply is stopped before the model says another word.
                    if (found != null) applyTaint(reply, listOfNotNull(event.source))
                }
                if (!event.isError && bubble.imageCallId == event.callId && reply.image.peek() != null) {
                    splitRunBubble(ravenId, bubble, fromImageSplit = true)
                }
            }
            else -> return
        }
    }

    private fun onRunSettled(ravenId: String, result: AgentRunResult) {
        val conversationId = Ravens.conversationId(ravenId)
        val activeBubble = bubbles[ravenId]
        val matchingActive = activeBubble != null && activeBubble.runId == result.runId

        val bubble: RunBubble =
            if (matchingActive) {
                activeBubble
            } else {
                // No matching in-memory bubble: check stored messages by runId (for example,
                // recovery after Force stop or WaitingForApproval across restart).
                val stored =
                    result.runId
                        .takeIf { it.isNotEmpty() }
                        ?.let { runId -> findStoredMessageByRunId(conversationId, runId) }
                when {
                    stored != null -> {
                        if (
                            (stored.status == MessageStatus.Stopped ||
                                stored.status == MessageStatus.Complete) &&
                                result.status == AgentRunStatus.Stopped
                        ) {
                            return
                        }
                        RunBubble(ravenId, liveFromStored(stored))
                    }
                    result.status == AgentRunStatus.WaitingForApproval -> {
                        val created =
                            LiveMessage(
                                id = ids(),
                                conversationId = conversationId,
                                role = MessageRole.Assistant,
                                createdAtMs = nextTime(conversationId),
                                initialStatus = MessageStatus.Streaming,
                                initialRunId = result.runId.ifEmpty { null },
                            )
                        RunBubble(ravenId, created)
                    }
                    result.status == AgentRunStatus.Completed ||
                        result.status == AgentRunStatus.Failed -> {
                        if (result.runId.isEmpty()) return
                        val created =
                            LiveMessage(
                                id = ids(),
                                conversationId = conversationId,
                                role = MessageRole.Assistant,
                                createdAtMs = nextTime(conversationId),
                                initialStatus = MessageStatus.Streaming,
                                initialRunId = result.runId,
                            )
                        RunBubble(ravenId, created)
                    }
                    else -> return
                }
            }

        if (result.runId.isNotEmpty()) {
            bubble.runId = result.runId
            bubble.message.runId.value = result.runId
        }

        val reply = bubble.message
        when (result.status) {
            AgentRunStatus.WaitingForApproval -> {
                val pending = result.pendingApproval ?: return
                val live = host.observe(ravenId).peek()
                reply.status.value = MessageStatus.Streaming
                reply.resuming.value = false
                if (live != null) {
                    val prior = priorRunBubbles(conversationId, result.runId, excludeId = reply.id)
                    if (live.toolCalls.isNotEmpty()) {
                        reply.steps.value =
                            keepResults(
                                rebuildStepsForBubble(live.toolCalls, prior, currentRavenNames()),
                                reply.steps.peek(),
                            )
                    }
                    if (reply.text.peek().isEmpty() && live.streamingText.isNotEmpty()) {
                        val ownText = stripPriorBubbleText(live.streamingText, prior)
                        if (ownText.isNotEmpty()) {
                            reply.text.value = ownText
                            bubble.newTurn = true
                        }
                    }
                }
                bubbles.put(ravenId, bubble)?.takeIf { it !== bubble }?.let { prev ->
                    prev.confirmingJob?.cancel()
                    prev.approvalLookupJob?.cancel()
                }
                runningSignal(ravenId).value = true
                if (bubble.pendingApproval?.approvalId != pending.approvalId) {
                    bubble.confirmingJob?.cancel()
                    bubble.confirmingJob = null
                    bubble.approvalLookupJob?.cancel()
                    bubble.approvalLookupJob = null
                }
                bubble.pendingApproval = pending
                showApproval(bubble, pending)
                persistMessage(reply, flush = true)
                notifyAttached(reply)
                // If the OS permission entered the pool while the runner was pausing, resolve the
                // PhonePoolMissing gate immediately so the runner advances to the next gate or runs.
                val livePool = phonePoolState?.peek()
                if (
                    livePool != null &&
                        pending.kind == ApprovalKind.PhonePoolMissing &&
                        pending.missingCapabilities.isNotEmpty() &&
                        livePool.granted.containsAll(pending.missingCapabilities)
                ) {
                    answer(conversationId, approved = true, grantDuration = GrantDuration.Once)
                }
            }
            AgentRunStatus.Completed -> {
                finishThinking(bubble)
                reply.resuming.value = false
                bubble.confirmingJob?.cancel()
                bubble.confirmingJob = null
                bubble.approvalLookupJob?.cancel()
                bubble.approvalLookupJob = null
                reply.approval.value = null
                bubble.pendingApproval = null
                if (reply.text.peek().isEmpty()) reply.text.value = result.finalText.orEmpty()
                if (bubble.fromImageSplit && !reply.hasVisibleContent()) {
                    dropEmptyBubble(ravenId, bubble, clearRunning = matchingActive)
                } else {
                    reply.errorKind.value = null
                    reply.errorMessage.value = null
                    reply.status.value = MessageStatus.Complete
                    settleBubble(ravenId, bubble, clearRunning = matchingActive)
                }
            }
            AgentRunStatus.Stopped -> {
                finishThinking(bubble)
                endBubbleInProgress(bubble)
                if (bubble.fromImageSplit && !reply.hasVisibleContent()) {
                    dropEmptyBubble(ravenId, bubble, clearRunning = matchingActive)
                } else {
                    reply.status.value = MessageStatus.Stopped
                    settleBubble(ravenId, bubble, clearRunning = matchingActive)
                }
            }
            AgentRunStatus.Failed -> {
                finishThinking(bubble)
                endBubbleInProgress(bubble)
                if (result.errorKind == ModelErrorKind.Refused) {
                    // A refusal can land mid-reply; the partial text before it is not an answer.
                    reply.text.value = ""
                    reply.fail(
                        ChatErrorKind.Refusal,
                        result.error?.takeIf { it.isNotBlank() } ?: Turns.refusalMessage(null, null),
                        MessageStatus.Refused,
                    )
                } else {
                    reply.fail(
                        chatErrorKind(result.errorKind),
                        result.error ?: "The reply failed. Please retry.",
                    )
                }
                settleBubble(ravenId, bubble, clearRunning = matchingActive)
            }
            AgentRunStatus.Idle,
            AgentRunStatus.Running -> Unit
        }
    }

    private fun onError(ravenId: String, error: Throwable) {
        val bubble = bubbles[ravenId] ?: return
        finishThinking(bubble)
        endBubbleInProgress(bubble)
        bubble.message.fail(
            ChatErrorKind.Server,
            "Something went wrong (${error.message ?: error::class.simpleName}). Please retry.",
        )
        settleBubble(ravenId, bubble, clearRunning = true)
    }

    // --- Runtime factory & tools ------------------------------------------------------------------

    /** Snapshots app settings and tools on [scope]'s thread before each wake-up runs on [io]. */
    private fun createRuntimeConfig(ravenId: String): AgentRuntimeConfig? {
        val profile = ravens.list.peek().firstOrNull { it.id == ravenId } ?: return null
        val mode = settings.backend.peek()
        val model = profile.model ?: settings.modelId.peek()
        val effort = settings.effort.peek().apiValue
        val directory = ravens.directory
        val home = directory.home(profile.id)
        val workspace =
            WorkspaceTools(
                home.workspace,
                directory.userFile,
                canWriteUser = profile.primary,
                shell = true,
                trust = home.trust,
                userTrust = directory.userTrust,
            )
        val provider = providerFor(mode)
        val agentClock =
            object : AgentClock {
                override fun nowMillis(): Long = clock()
            }
        val deviceDataTools =
            if (location != null && contacts != null && calendar != null) {
                DeviceDataTools(location, contacts, calendar).all()
            } else {
                emptyList()
            }
        val notificationTools =
            notificationBackend?.let { backend ->
                NotificationTools(
                    backend = backend,
                    triageReader = {
                        QuarantinedReader(
                            provider = provider,
                            model = model,
                            clock = agentClock,
                            filterMode = settings::sensitiveFilterMode,
                        )
                    },
                    onReceipt = { receipt -> host.recordReceipt(profile.id, receipt) },
                    filterMode = settings::sensitiveFilterMode,
                ).all()
            } ?: emptyList()
        val webSearchTools =
            WebSearchTools(
                backend = webSearchFor(mode, model),
                onReceipt = { receipt -> host.recordReceipt(profile.id, receipt) },
            ).all()
        val interAgentTools =
            InterAgentTools(
                currentAgentId = profile.id,
                relay = RavenRelay(host::deliverToAgent),
                filterMode = settings::sensitiveFilterMode,
            ).all()
        val tools =
            workspace.all() +
                listOfNotNull(if (images != null) ImageTool(profile.id) else null) +
                TimerTools(profile.id, timerStore).all() +
                (intents?.let { IntentTools(it).all() } ?: emptyList()) +
                deviceDataTools +
                notificationTools +
                interAgentTools +
                webSearchTools +
                listOfNotNull(
                    if (process.isDebug && debugBiometricEnabled && mode == BackendMode.Fake) {
                        DebugBiometricCheckTool
                    } else {
                        null
                    }
                ) +
                extraTools
        return AgentRuntimeConfig(
            model = model,
            provider = provider,
            tools = AgentToolRegistry(tools),
            systemPrompt = "",
            // Every raven can answer with cards (`RAVEN-R10.md` R10e): the section costs about
            // 900 tokens a request and is built once.
            systemPromptSource = { directory.prompt(profile.id, extraSections = listOf(CARD_PROMPT)) },
            reasoningEffort = effort,
            maxTokens = ChatRequest.DEFAULT_MAX_TOKENS,
            scopeStore = EnsuringScopeStore(scopeStore, profile),
            phonePool = effectivePhonePool,
            timeZone = ZoneId::systemDefault,
            readImage = if (seesPictures(model)) home::readImage else null,
        )
    }

    /** Makes [prompt]'s image for [ravenId]'s active run; called on [scope]'s thread. */
    private suspend fun makeImage(
        ravenId: String,
        runId: String,
        callId: String,
        idempotencyKey: String,
        prompt: String,
    ): ToolExecutionResult {
        val store = images ?: return imageFailed("Images aren't available here.")
        var bubble =
            bubbles[ravenId]?.takeIf { it.runId == null || it.runId == runId }
                ?: return imageFailed("The image couldn't be made.")
        // If a second image tool call reaches scope before the previous call's ToolResult event
        // drained from AgentHost's channel, split the completed image bubble first so each image
        // gets its own bubble in order.
        if (bubble.message.image.peek() != null) {
            if (bubble.runId == null) {
                bubble.runId = runId
                bubble.message.runId.value = runId
            }
            splitRunBubble(ravenId, bubble, fromImageSplit = true)
            bubble =
                bubbles[ravenId]?.takeIf { it.runId == runId }
                    ?: return imageFailed("The image couldn't be made.")
        }
        val reply = bubble.message
        val mode = settings.backend.peek()
        val key = keys.fal.getKey()
        if (mode == BackendMode.OpenRouter && key.isBlank()) {
            return imageFailed("The person hasn't added an image key (fal) in Settings.")
        }
        val backend = if (mode == BackendMode.Fake) backends.fakeImage else backends.image
        val outputFile = imageArtifactFile(store, idempotencyKey)
        val activeKeys =
            buildList {
                keys.openRouter.getKey().ifBlank { null }?.let { add(it) }
                key.ifBlank { null }?.let { add(it) }
            }
        val safePrompt = VaultPlaceholders.redactSecrets(prompt, activeKeys)
        val request = ImageRequest(key, settings.imageModel.peek().id, safePrompt, outputFile)
        val destination =
            if (mode == BackendMode.Fake) {
                "fake://fal/${request.model}"
            } else {
                (backend as? FalImageBackend)?.endpointFor(request.model)
                    ?: "${FalImageBackend.DEFAULT_QUEUE_BASE}/${request.model}"
            }
        val wireBody = FalImageBackend.submitBody(request.model, request.prompt)
        host.recordReceipt(
            agentId = ravenId,
            receipt =
                PrivacyReceipt(
                    runId = runId,
                    provider = "fal",
                    model = request.model,
                    destination = destination,
                    requestPayloadRedacted = wireBody,
                    substitutedSecrets = emptyList(),
                    timestampMillis = clock(),
                    turnIndex = 0,
                    payloadBytes = wireBody.toByteArray(Charsets.UTF_8).size,
                ),
        )
        reply.imagePrompt.value = safePrompt
        var outcome = imageFailed("The image couldn't be made.")
        try {
            backend.events(request).collect { event ->
                when (event) {
                    is ImageEvent.Queued -> reply.imageQueuePosition.value = event.position
                    ImageEvent.Running -> reply.imageQueuePosition.value = null
                    is ImageEvent.Completed -> {
                        val item =
                            MediaItem(
                                id = ids(),
                                threadId = reply.conversationId,
                                messageId = reply.id,
                                prompt = safePrompt,
                                model = request.model,
                                width = event.width,
                                height = event.height,
                                path = event.file.absolutePath,
                                createdAtMs = clock(),
                            )
                        store.media.add(item)
                        bubble.imageCallId = callId
                        reply.image.value = item
                        outcome =
                            ToolExecutionResult(
                                "The image is made and shown to the person.",
                                provenance = Provenance.Trusted,
                            )
                    }
                    // Fixed text: a refusal or error body may quote outside data.
                    is ImageEvent.Refused ->
                        outcome = imageFailed("The image model declined this prompt.")
                    is ImageEvent.Failed ->
                        outcome =
                            imageFailed(
                                "The image couldn't be made (${event.error.kind.name}). Retrying may work."
                            )
                }
            }
        } finally {
            reply.imageQueuePosition.value = null
            if (reply.image.peek() == null) reply.imagePrompt.value = null
        }
        return outcome
    }

    /**
     * `generate_image`: makes the image for the reply being written on [scope]'s thread, and checks
     * `media/<idempotencyKey>.png` on crash recovery (`RAVEN-R6.md` §2). Its results are fixed
     * text, so they never taint the run.
     */
    private inner class ImageTool(private val ravenId: String) : AgentTool<ImageArgs> {
        override val name: String = IMAGE_TOOL
        override val description: String =
            "Creates an image with an image model and shows it to the person in your reply. Call it whenever " +
                "they ask for a picture, photo, drawing, illustration, logo, wallpaper or any other visual. " +
                "Write one detailed prompt: subject, setting, style, lighting and composition. One image per reply."
        override val parameters: Schema<ImageArgs> =
            Schemas.objectOf {
                field("prompt", ImageArgs::prompt, Schemas.string().nonBlank())
                construct { m -> ImageArgs(m["prompt"] as String) }
            }

        // Spends credits and sends the prompt out: SideEffect -> AtMostOnce + asks when tainted.
        override val risk: ToolRisk = ToolRisk.SideEffect
        override val requiredCapabilities: Set<Capability> = setOf(Capability.ImageGeneration)

        override suspend fun execute(
            args: ImageArgs,
            context: ToolCallContext,
        ): ToolExecutionResult =
            withContext(scopeDispatcher) {
                try {
                    makeImage(
                        ravenId = ravenId,
                        runId = context.runId,
                        callId = context.callId,
                        idempotencyKey = context.idempotencyKey,
                        prompt = args.prompt.trim(),
                    )
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Exception) {
                    imageFailed("The image couldn't be made.")
                }
            }

        override suspend fun recoverAfterInterrupt(
            args: ImageArgs,
            context: ToolCallContext,
        ): ToolExecutionResult? {
            val store = images ?: return null
            val artifact = imageArtifactFile(store, context.idempotencyKey)
            if (!artifact.isFile || artifact.length() == 0L) return null
            withContext(scopeDispatcher) {
                val bubble =
                    bubbles[ravenId]?.takeIf { it.runId == null || it.runId == context.runId }
                        ?: return@withContext
                val reply = bubble.message
                if (reply.image.peek() == null) {
                    val existing =
                        store.media.items.peek().firstOrNull {
                            it.path == artifact.absolutePath || it.messageId == reply.id
                        }
                    if (existing != null) {
                        reply.imagePrompt.value = existing.prompt
                        reply.image.value = existing
                    }
                }
                if (reply.image.peek() != null) {
                    bubble.imageCallId = context.callId
                }
            }
            return ToolExecutionResult(
                "The image is made and shown to the person.",
                provenance = Provenance.Trusted,
            )
        }
    }

    private data class ImageArgs(val prompt: String)

    // --- Bubble, persistence, approval & helper plumbing ------------------------------------------

    private class RunBubble(
        val ravenId: String,
        val message: LiveMessage,
    ) {
        var runId: String? = message.runId.peek()
        var thinkingStartedAtMs: Long? = null
        var newTurn: Boolean = false
        var pendingApproval: PendingApproval? = null
        var confirmingJob: Job? = null
        var approvalLookupJob: Job? = null
        var firstInboxSeen: Boolean = false
        /**
         * `true` when this bubble was opened automatically after an image landed in the previous
         * bubble of the same run; dropped on settle or stop if nothing arrives after the image.
         */
        var fromImageSplit: Boolean = false
        /** Tool call id of the `generate_image` call whose image landed on this bubble. */
        var imageCallId: String? = null
    }

    /**
     * Settles [bubble] as [MessageStatus.Complete] and opens a new streaming [RunBubble] for the
     * same run below it, preserving the run's taint state.
     *
     * Used both for mid-run steering (so the new bubble sits below the person's steering message
     * and marks it as seen) and right after a generated image lands ([fromImageSplit] = `true`, so
     * subsequent reasoning, steps, text, or further images appear below the image in chronological
     * order rather than above it inside the same bubble).
     */
    private fun splitRunBubble(
        ravenId: String,
        bubble: RunBubble,
        fromImageSplit: Boolean,
    ) {
        val runId = bubble.runId ?: return
        val done = bubble.message
        finishThinking(bubble)
        done.resuming.value = false
        done.imageQueuePosition.value = null
        done.status.value = MessageStatus.Complete
        persistMessage(done, flush = false)
        notifyAttached(done)
        openContinuationBubble(
            ravenId = ravenId,
            conversationId = done.conversationId,
            runId = runId,
            tainted = done.tainted.peek(),
            taintSources = done.taintSources.peek(),
            fromImageSplit = fromImageSplit,
        )
    }

    private fun openContinuationBubble(
        ravenId: String,
        conversationId: String,
        runId: String,
        tainted: Boolean,
        taintSources: List<String>,
        fromImageSplit: Boolean,
    ) {
        val next =
            LiveMessage(
                id = ids(),
                conversationId = conversationId,
                role = MessageRole.Assistant,
                createdAtMs = nextTime(conversationId),
                initialStatus = MessageStatus.Streaming,
                initialRunId = runId,
                initialTainted = tainted,
                initialTaintSources = taintSources,
            )
        val nextBubble =
            RunBubble(ravenId, next).apply {
                firstInboxSeen = true
                this.fromImageSplit = fromImageSplit
            }
        bubbles[ravenId] = nextBubble
        persistMessage(next, flush = true)
        notifyAttached(next)
    }

    /**
     * Removes an empty continuation bubble opened after an image when the run finishes, stops, or
     * receives a steering message before any post-image output lands in it.
     */
    private fun dropEmptyBubble(ravenId: String, bubble: RunBubble, clearRunning: Boolean) {
        bubble.confirmingJob?.cancel()
        bubble.confirmingJob = null
        bubble.approvalLookupJob?.cancel()
        bubble.approvalLookupJob = null
        bubble.pendingApproval = null
        if (clearRunning && bubbles[ravenId] === bubble) {
            bubbles.remove(ravenId)
            runningSignal(ravenId).value = false
        }
        repository.deleteMessage(bubble.message.id)
        store.flushDisk()
        notifyDropped(bubble.message.conversationId, bubble.message.id)
    }

    private fun LiveMessage.hasVisibleContent(): Boolean =
        text.peek().isNotBlank() ||
            thinking.peek().isNotBlank() ||
            steps.peek().isNotEmpty() ||
            imagePrompt.peek() != null ||
            image.peek() != null

    private fun runningSignal(ravenId: String): Signal<Boolean> =
        runningSignals.getOrPut(ravenId) { signal(false) }

    private fun preflightOrFail(
        ravenId: String,
        conversationId: String,
        afterMs: Long,
    ): Boolean {
        val profile = ravens.list.peek().firstOrNull { it.id == ravenId }
        if (profile == null) {
            val failed =
                LiveMessage(
                    id = ids(),
                    conversationId = conversationId,
                    role = MessageRole.Assistant,
                    createdAtMs = nextTime(conversationId, afterMs),
                    initialStatus = MessageStatus.Error,
                    initialErrorKind = ChatErrorKind.InvalidRequest,
                    initialErrorMessage = "This raven is gone.",
                )
            persistMessage(failed, flush = true)
            notifyAttached(failed)
            return false
        }
        if (settings.backend.peek() == BackendMode.OpenRouter && keys.openRouter.getKey().isBlank()) {
            val failed =
                LiveMessage(
                    id = ids(),
                    conversationId = conversationId,
                    role = MessageRole.Assistant,
                    createdAtMs = nextTime(conversationId, afterMs),
                    initialStatus = MessageStatus.Error,
                    initialErrorKind = ChatErrorKind.MissingKey,
                    initialErrorMessage =
                        "Connect your OpenRouter account to get replies.",
                )
            persistMessage(failed, flush = true)
            notifyAttached(failed)
            return false
        }
        return true
    }

    private fun openPendingBubble(
        ravenId: String,
        conversationId: String,
        afterMs: Long,
    ): LiveMessage {
        val reply =
            LiveMessage(
                id = ids(),
                conversationId = conversationId,
                role = MessageRole.Assistant,
                createdAtMs = nextTime(conversationId, afterMs),
                initialStatus = MessageStatus.Streaming,
            )
        bubbles[ravenId] = RunBubble(ravenId, reply)
        runningSignal(ravenId).value = true
        return reply
    }

    private fun obtainBubbleForRun(
        ravenId: String,
        conversationId: String,
        runId: String,
    ): RunBubble {
        val current = bubbles[ravenId]
        if (current != null && current.runId == runId) return current
        val stored = findStoredMessageByRunId(conversationId, runId)
        if (current != null && current.runId == null) {
            if (stored == null) return current
            // A message sent before recovery resumed this run opened a pending bubble, and the
            // resumed run took that message in as steering. The run keeps the bubble it already
            // has; the pending one was never saved, so only the open conversation drops it.
            notifyDropped(conversationId, current.message.id)
        }
        val settledImageBubble =
            stored != null && stored.status == MessageStatus.Complete && stored.imagePrompt != null
        val live =
            if (stored != null && !settledImageBubble) {
                liveFromStored(stored)
            } else {
                LiveMessage(
                    id = ids(),
                    conversationId = conversationId,
                    role = MessageRole.Assistant,
                    createdAtMs = nextTime(conversationId),
                    initialStatus = MessageStatus.Streaming,
                    initialRunId = runId,
                    initialTainted = stored?.tainted == true,
                    initialTaintSources = stored?.taintSources.orEmpty(),
                )
            }
        return RunBubble(ravenId, live).also { next ->
            if (settledImageBubble) {
                next.firstInboxSeen = true
                next.fromImageSplit = true
            }
            bubbles.put(ravenId, next)?.takeIf { it !== next }?.let { prev ->
                prev.confirmingJob?.cancel()
                prev.approvalLookupJob?.cancel()
            }
        }
    }

    private fun enqueueUnsentUserMessages(
        ravenId: String,
        history: List<LiveMessage>,
        latest: LiveMessage,
        screenEvent: InboxEvent.ExternalEvent? = null,
        shareEvent: InboxEvent.ExternalEvent? = null,
        includeLatestUserMessage: Boolean = true,
        latestProvenance: Provenance = Provenance.Trusted,
    ) {
        val lastSentIdx =
            history.indexOfLast { it.role == MessageRole.Assistant && it.runId.peek() != null }
        val pendingUsers =
            history
                .drop(lastSentIdx + 1)
                .filter { it.role == MessageRole.User }
                .let { list -> if (list.any { it.id == latest.id }) list else list + latest }
        val canFg = process.isForeground.peek()
        val batch = ArrayList<InboxEvent>(pendingUsers.size + 2)
        for ((idx, msg) in pendingUsers.withIndex()) {
            val isLatest = idx == pendingUsers.lastIndex
            // Attached screen / share events go right before the turn they were sent with
            // (`RAVEN-R8.md` §4.3, `SHARE-TARGETS.md` §7).
            if (isLatest) {
                if (screenEvent != null) batch += screenEvent
                if (shareEvent != null) batch += shareEvent
            }
            if (msg.photos.isNotEmpty() && (!isLatest || shareEvent == null)) {
                batch += ShareAttachments.photoEvent(msg.id, msg.photos, msg.createdAtMs)
            }
            // A picture sent without a word has no words to send.
            val saidSomething = msg.text.peek().isNotEmpty()
            if (saidSomething && (!isLatest || includeLatestUserMessage)) {
                batch +=
                    InboxEvent.UserMessage(
                        id = msg.id,
                        text = msg.text.peek(),
                        provenance = if (isLatest) latestProvenance else Provenance.Trusted,
                        createdAtMillis = msg.createdAtMs,
                    )
            }
        }
        if (batch.isEmpty()) return
        host.enqueue(
            agentId = ravenId,
            events = batch,
            wake = true,
            canStartForeground = canFg,
            interactive = true,
        )
    }

    private fun findStoredMessageByRunId(conversationId: String, runId: String): ChatMessage? =
        repository.loadMessages(conversationId).lastOrNull {
            it.role == MessageRole.Assistant && it.runId == runId
        }

    private fun priorRunBubbles(
        conversationId: String,
        runId: String,
        excludeId: String,
    ): List<ChatMessage> {
        if (runId.isEmpty()) return emptyList()
        return repository.loadMessages(conversationId).filter {
            it.role == MessageRole.Assistant && it.runId == runId && it.id != excludeId
        }
    }

    private fun rebuildStepsForBubble(
        toolCalls: List<AgentToolCallState>,
        prior: List<ChatMessage>,
        ravenNames: Map<String, String>,
    ): List<ReplyStep> {
        if (prior.isEmpty()) return rebuildSteps(toolCalls, ravenNames)
        val lastPriorImageIdx = prior.indexOfLast { it.imagePrompt != null }
        val (relevantCalls, priorStepCount) =
            if (lastPriorImageIdx >= 0) {
                val priorImageCount = prior.count { it.imagePrompt != null }
                var seen = 0
                val imageCallIdx =
                    toolCalls.indexOfFirst {
                        it.toolName == IMAGE_TOOL &&
                            it.status == AgentToolCallStatus.Done &&
                            ++seen == priorImageCount
                    }
                val calls = if (imageCallIdx >= 0) toolCalls.drop(imageCallIdx + 1) else toolCalls
                val trailingSteps = prior.drop(lastPriorImageIdx + 1).sumOf { it.steps.size }
                calls to trailingSteps
            } else {
                toolCalls to prior.sumOf { it.steps.size }
            }
        return rebuildSteps(relevantCalls, ravenNames).drop(priorStepCount)
    }

    private fun stripPriorBubbleText(streamingText: String, prior: List<ChatMessage>): String {
        if (prior.isEmpty() || streamingText.isEmpty()) return streamingText
        val priorPrefix = prior.mapNotNull { it.text.takeIf(String::isNotEmpty) }.joinToString("\n\n")
        if (priorPrefix.isEmpty()) return streamingText
        return when {
            streamingText == priorPrefix -> ""
            streamingText.startsWith("$priorPrefix\n\n") ->
                streamingText.removePrefix("$priorPrefix\n\n")
            else -> streamingText
        }
    }

    private fun liveFromStored(stored: ChatMessage): LiveMessage =
        LiveMessage.fromSnapshot(stored).also { live ->
            val media = images?.media?.items?.peek()?.firstOrNull { it.messageId == live.id }
            if (media != null) {
                live.image.value = media
                if (live.imagePrompt.peek() == null) live.imagePrompt.value = media.prompt
            }
        }

    /** What the person calls [source], one of a message's taint sources: "WhatsApp", "a picture". */
    internal fun sourceName(source: String): String =
        shortTaintLabel(source, currentRavenNames(), appName)

    private fun showApproval(bubble: RunBubble, pending: PendingApproval) {
        bubble.approvalLookupJob?.cancel()
        bubble.approvalLookupJob = null
        val names = currentRavenNames()
        bubble.message.approval.value = approvalFor(pending, ravenNames = names, appName = appName)
        if (pending.toolName == "reply_notification" && notificationBackend != null) {
            val id = jsonFields(pending.argumentsJson).text("id").trim()
            if (id.isNotEmpty()) {
                val approvalId = pending.approvalId
                bubble.approvalLookupJob =
                    scope.launch {
                        val label =
                            try {
                                withContext(io) {
                                    when (val outcome = notificationBackend.read(listOf(id))) {
                                        is NotificationReadOutcome.Found ->
                                            outcome.notifications
                                                .firstOrNull { it.metadata.id == id }
                                                ?.metadata
                                                ?.appLabel
                                                ?.trim()
                                                ?.takeIf { it.isNotEmpty() }
                                        else -> null
                                    }
                                }
                            } catch (ce: CancellationException) {
                                throw ce
                            } catch (_: Exception) {
                                null
                            }
                        if (
                            label != null &&
                                !closed &&
                                bubbles[bubble.ravenId] === bubble &&
                                bubble.pendingApproval?.approvalId == approvalId
                        ) {
                            val current = bubble.message.approval.peek()
                            val updated = approvalFor(pending, notificationAppLabel = label, ravenNames = currentRavenNames())
                            if (current != null) {
                                bubble.message.approval.value =
                                    current.copy(title = updated.title, summary = updated.summary)
                            }
                        }
                    }
            }
        }
    }

    /**
     * Resolves any pending [ApprovalKind.PhonePoolMissing] approvals whose missing capabilities
     * have all entered [pool]. Safe because `AgentRunner` keeps the phone-pool gate isolated from
     * `Ask`, taint, and always-ask gates (`RAVEN-R8.md` §6.2).
     */
    private fun autoResolvePhonePoolApprovals(pool: PhonePoolState) {
        val ready =
            bubbles.entries
                .filter { (_, bubble) ->
                    val pending = bubble.pendingApproval
                    pending != null &&
                        pending.kind == ApprovalKind.PhonePoolMissing &&
                        pending.missingCapabilities.isNotEmpty() &&
                        pool.granted.containsAll(pending.missingCapabilities)
                }
                .map { it.key }
        for (ravenId in ready) {
            answer(Ravens.conversationId(ravenId), approved = true, grantDuration = GrantDuration.Once)
        }
    }

    private fun applyTaint(reply: LiveMessage, sources: List<String>, flush: Boolean = false) {
        // Sources before the flag: MessageRow remounts cards when tainted flips and peeks sources.
        reply.taintSources.value = TaintSources.collect(reply.taintSources.peek() + sources)
        reply.tainted.value = true
        persistMessage(reply, flush = flush)
    }

    private fun settleBubble(ravenId: String, bubble: RunBubble, clearRunning: Boolean) {
        if (clearRunning && bubbles[ravenId] === bubble) {
            bubbles.remove(ravenId)
            runningSignal(ravenId).value = false
        }
        persistMessage(bubble.message, flush = true)
        notifyAttached(bubble.message)
    }

    private fun persistMessage(reply: LiveMessage, flush: Boolean) {
        val snap = reply.toSnapshot()
        val now = clock()
        val existing = repository.conversation(reply.conversationId)
        val preview =
            when {
                snap.text.isNotBlank() -> Turns.preview(snap.text)
                snap.errorMessage != null -> Turns.preview(snap.errorMessage)
                else -> existing?.lastPreview.orEmpty()
            }
        val conversation =
            (existing ?: Conversation(reply.conversationId, Turns.DEFAULT_TITLE, now, now)).copy(
                updatedAtMs = now,
                lastPreview = preview,
            )
        repository.saveMessage(snap, conversation)
        if (flush) {
            store.flushDisk()
        }
    }

    private fun notifyAttached(message: LiveMessage) {
        if (attachedConversationId == message.conversationId) {
            onAttachedMessage?.invoke(message)
        }
    }

    private fun notifyDropped(conversationId: String, messageId: String) {
        if (attachedConversationId == conversationId) {
            onDroppedMessage?.invoke(messageId)
        }
    }

    private fun nextTime(conversationId: String, minAfterMs: Long = Long.MIN_VALUE): Long {
        val lastStored = repository.loadMessages(conversationId).lastOrNull()?.createdAtMs ?: Long.MIN_VALUE
        val base = maxOf(lastStored, minAfterMs)
        return maxOf(clock(), if (base == Long.MIN_VALUE) clock() else base + 1L)
    }

    private fun endBubbleInProgress(bubble: RunBubble) {
        val reply = bubble.message
        bubble.confirmingJob?.cancel()
        bubble.confirmingJob = null
        bubble.approvalLookupJob?.cancel()
        bubble.approvalLookupJob = null
        bubble.pendingApproval = null
        reply.approval.value = null
        reply.resuming.value = false
        reply.steps.value =
            reply.steps.peek().map {
                if (it.state == StepState.Running) it.copy(state = StepState.Failed) else it
            }
        reply.imageQueuePosition.value = null
        if (reply.image.peek() == null) reply.imagePrompt.value = null
    }

    private fun finishThinking(bubble: RunBubble) {
        val started = bubble.thinkingStartedAtMs ?: return
        val reply = bubble.message
        if (reply.thinkingDurationSeconds.peek() == null) {
            reply.thinkingDurationSeconds.value =
                ((clock() - started) / 1000L).toInt().coerceAtLeast(0)
        }
    }

    private fun currentRavenNames(): Map<String, String> =
        ravens.list.peek().associate { it.id to it.identity.name }

    internal fun formatWorkingText(activeIds: List<String>): String =
        if (activeIds.size == 1) {
            val id = activeIds.single()
            val name = ravens.list.peek().firstOrNull { it.id == id }?.identity?.name ?: "Raven"
            "$name is working…"
        } else {
            "${activeIds.size} ravens working…"
        }

    internal companion object {
        /** The prompt section that teaches the model `crow-ui` cards from Lens's catalog. */
        val CARD_PROMPT: String by lazy { GenUiPromptBuilder.build(GenUiStandard.catalog()) }

        const val STATUS_CHANNEL_ID: String = "raven:status"
        const val IMAGE_TOOL: String = "generate_image"
        const val DEBUG_BIOMETRIC_TOOL: String = "debug_biometric_check"

        private data class DebugBiometricArgs(val action: String, val summary: String)

        /**
         * Debug-only FakeBackend tool exercising real biometric / screen-lock approval prompts on
         * an emulator (`RAVEN-R7.md` §8). Never registered in release builds or OpenRouter mode.
         */
        private val DebugBiometricCheckTool: AgentTool<DebugBiometricArgs> =
            object : AgentTool<DebugBiometricArgs> {
                override val name: String = DEBUG_BIOMETRIC_TOOL
                override val description: String = "Debug-only biometric confirmation check."
                override val parameters: Schema<DebugBiometricArgs> =
                    Schemas.objectOf {
                        field("action", DebugBiometricArgs::action, Schemas.string().nonBlank())
                        field("summary", DebugBiometricArgs::summary, Schemas.string().nonBlank())
                        construct { m ->
                            DebugBiometricArgs(m["action"] as String, m["summary"] as String)
                        }
                    }
                override val risk: ToolRisk = ToolRisk.SideEffect
                override val alwaysAskCategory: AlwaysAskCategory = AlwaysAskCategory.Money

                override suspend fun execute(
                    args: DebugBiometricArgs,
                    context: ToolCallContext,
                ): ToolExecutionResult =
                    ToolExecutionResult(
                        "Confirmed ${args.action}.",
                        provenance = Provenance.Trusted,
                    )
            }

        /** What a Retry tells the raven: the person wants another answer to what they last said. */
        const val RETRY_NOTE: String = "The person asked you to answer again."

        private const val SUMMARY_LIMIT = 600
        private const val TITLE_LIMIT = 80
        private const val SEARCH_PRICE =
            "OpenRouter charges your credits: about 1¢ a search, plus what the model costs to read the pages."
        private val IDLE_SIGNAL: Read<Boolean> = signal(false)

        fun imageArtifactFile(store: ImageStore, idempotencyKey: String): File {
            val safe = idempotencyKey.replace(Regex("[^A-Za-z0-9._-]"), "_")
            return File(store.dir, "$safe.png")
        }

        /** What a search came to: "5 sources · $0.01". */
        fun searchDetail(found: WebSearchResult): String {
            val count = found.sources.size
            val pages =
                when (count) {
                    0 -> "No sources"
                    1 -> "1 source"
                    else -> "$count sources"
                }
            val cost = found.costUsd?.takeIf { it.signum() > 0 } ?: return pages
            return "$pages · " + if (cost < CENT) "<$0.01" else "$" + cost.setScale(2, RoundingMode.HALF_UP).toPlainString()
        }

        private val CENT = BigDecimal("0.01")

        /**
         * [rebuilt] with what [shown] already knew about the same steps. Rebuilt steps come from
         * the run's tool calls, which don't hold results, so a search would lose its sources when
         * the reply pauses for an approval or resumes.
         */
        fun keepResults(rebuilt: List<ReplyStep>, shown: List<ReplyStep>): List<ReplyStep> =
            rebuilt.mapIndexed { i, step ->
                val old = shown.getOrNull(i)?.takeIf { it.title == step.title } ?: return@mapIndexed step
                step.copy(detail = old.detail, sources = old.sources)
            }

        fun rebuildSteps(
            toolCalls: List<AgentToolCallState>,
            ravenNames: Map<String, String> = emptyMap(),
        ): List<ReplyStep> =
            toolCalls
                .filter { it.toolName != IMAGE_TOOL }
                .map { tc ->
                    ReplyStep(
                        title = stepTitle(tc.toolName, tc.argumentsJson, ravenNames),
                        state =
                            when (tc.status) {
                                AgentToolCallStatus.Running -> StepState.Running
                                AgentToolCallStatus.Done -> StepState.Done
                                AgentToolCallStatus.Failed -> StepState.Failed
                            },
                        callId = tc.callId,
                    )
                }

        /** What the approval card shows for [pending], and why it asks (`RAVEN-R5C.md` §3.4, `RAVEN-R7.md` §4). */
        fun approvalFor(
            pending: PendingApproval,
            notificationAppLabel: String? = null,
            ravenNames: Map<String, String> = emptyMap(),
            appName: (packageName: String) -> String? = { null },
        ): ReplyApproval {
            val args = jsonFields(pending.argumentsJson)
            val path = args.text("path")
            val (title, summary) =
                when (pending.toolName) {
                    "read" -> "Read $path?" to "Read workspace file $path."
                    "write" -> "Save $path?" to clip(args.text("content"), SUMMARY_LIMIT)
                    "edit" ->
                        "Change $path?" to
                            "Replace “${clip(args.text("old"), SUMMARY_LIMIT / 2)}” with “${clip(args.text("new"), SUMMARY_LIMIT / 2)}”"
                    "glob" -> "Look for files?" to clip(args.text("pattern"), SUMMARY_LIMIT)
                    "grep" -> "Search files?" to clip(args.text("pattern"), SUMMARY_LIMIT)
                    "sh" -> "Run command?" to clip(args.text("command"), SUMMARY_LIMIT)
                    "set_timer" -> "Set timer “${args.text("label")}”?" to clip(args.text("prompt"), SUMMARY_LIMIT)
                    "list_timers" -> "Check timers?" to "List this raven's scheduled timers."
                    "cancel_timer" -> "Cancel timer ${args.text("id")}?" to "Remove timer ${args.text("id")}."
                    InterAgentTools.TOOL_SEND_TO_RAVEN -> {
                        val targetId = args.text("to_raven_id").trim()
                        val targetName =
                            ravenNames[targetId]?.takeIf { it.isNotBlank() }
                                ?: targetId.ifBlank { "another raven" }
                        val body = args.text("message").trim()
                        val bodySummary =
                            if (body.isNotEmpty()) clip(body, SUMMARY_LIMIT)
                            else "Sends a message to $targetName."
                        "Message $targetName?" to bodySummary
                    }
                    // The whole query, never clipped: it leaves the phone, so its end must show too.
                    WebSearchTools.TOOL_WEB_SEARCH ->
                        "Search the web?" to
                            "“${clip(args.text("query"), WebSearchTools.MAX_QUERY_LENGTH)}”\n\n$SEARCH_PRICE"
                    IMAGE_TOOL -> "Make an image?" to clip(args.text("prompt"), SUMMARY_LIMIT)
                    DEBUG_BIOMETRIC_TOOL ->
                        "Confirm ${args.text("action").ifBlank { "sensitive action" }}?" to
                            clip(args.text("summary").ifBlank { "Biometric confirmation check." }, SUMMARY_LIMIT)
                    else ->
                        intentApproval(pending.toolName, args)
                            ?: deviceDataApproval(pending.toolName, args)
                            ?: notificationApproval(pending.toolName, args, notificationAppLabel)
                            ?: ("Let it use ${pending.toolName}?" to clip(pending.argumentsJson, SUMMARY_LIMIT))
                }
            val missingLabels =
                pending.missingCapabilities.joinToString(", ") { CapabilityMeta.label(it) }
            val cleanScopeGrant =
                !pending.tainted &&
                    pending.kind == ApprovalKind.ScopeGrant &&
                    !pending.requiresBiometrics
            val (taintReason, taintFresh) =
                if (pending.tainted) taintExplanation(pending.taintSources, ravenNames, appName) else ("" to false)
            val reason =
                when {
                    pending.kind == ApprovalKind.PhonePoolMissing -> {
                        val base =
                            if (missingLabels.isNotEmpty()) {
                                "Raven doesn't have device permission for $missingLabels yet."
                            } else {
                                "Raven doesn't have the device permission needed for this action yet."
                            }
                        if (pending.tainted) "$base $taintReason" else base
                    }
                    pending.tainted -> taintReason
                    cleanScopeGrant ->
                        if (missingLabels.isNotEmpty()) {
                            "This raven doesn't have $missingLabels enabled yet. Allow it once, for this task, or always."
                        } else {
                            "Allow this once, for this task, or always."
                        }
                    else -> "It asks before this every time."
                }
            val durations =
                if (cleanScopeGrant) {
                    listOf(GrantDuration.Once, GrantDuration.ForThisTask, GrantDuration.Always)
                } else {
                    emptyList()
                }
            return ReplyApproval(
                title = title,
                summary = summary,
                reason = reason,
                untrusted = pending.tainted,
                canStartFresh = taintFresh,
                kind = pending.kind,
                grantDurations = durations,
                alwaysAskCategory = pending.alwaysAskCategory,
                requiresBiometrics = pending.requiresBiometrics,
                missingCapabilities = pending.missingCapabilities,
            )
        }

        /** Formats [taintSources] into `(reason, canStartFresh)` for a tainted approval (`RAVEN-R7.md` §4). */
        internal fun taintExplanation(
            taintSources: List<String>,
            ravenNames: Map<String, String> = emptyMap(),
            appName: (packageName: String) -> String? = { null },
        ): Pair<String, Boolean> {
            // Empty only on approvals logged before R7b named their sources.
            if (taintSources.isEmpty()) {
                return "It read something from outside in this conversation. Start fresh to stop it asking." to true
            }
            val promptFiles = taintSources.filter { it in PROMPT_FILE_SOURCES }
            val otherSources = taintSources.filter { it !in PROMPT_FILE_SOURCES }
            if (promptFiles.isNotEmpty()) {
                val hasUser = TaintSources.FILE_USER in promptFiles
                val hasIndex = TaintSources.FILE_MEMORY_INDEX in promptFiles
                val lead =
                    when {
                        hasUser && hasIndex -> "USER.md and memory/INDEX.md have text you haven't reviewed."
                        hasUser -> "USER.md has text you haven't reviewed."
                        else -> "Its memory index (memory/INDEX.md) has text you haven't reviewed."
                    }
                val also =
                    if (otherSources.isNotEmpty()) {
                        " Also saw ${otherSources.joinToString(", ") { shortTaintLabel(it, ravenNames, appName) }}."
                    } else {
                        ""
                    }
                val action =
                    if (hasUser && hasIndex) " Review and save them to stop it asking."
                    else " Review it and save it to stop it asking."
                return (lead + also + action) to false
            }
            val lead =
                if (otherSources.size > 1 && otherSources.all { it.startsWith(TaintSources.PREFIX_FILE) }) {
                    val paths = otherSources.joinToString(", ") { it.removePrefix(TaintSources.PREFIX_FILE) }
                    "It read unreviewed notes ($paths) in this conversation"
                } else {
                    val primary = describeTaintSource(otherSources.first(), ravenNames, appName)
                    if (otherSources.size > 1) {
                        val extras = otherSources.drop(1).joinToString(", ") { shortTaintLabel(it, ravenNames, appName) }
                        "$primary; also: $extras"
                    } else {
                        primary
                    }
                }
            return "$lead. Start fresh to stop it asking." to true
        }

        private val PROMPT_FILE_SOURCES: Set<String> =
            setOf(TaintSources.FILE_USER, TaintSources.FILE_MEMORY_INDEX)

        /** An app's own name, or its package when the phone no longer knows it. */
        private fun nameOfApp(packageName: String, appName: (String) -> String?): String =
            appName(packageName)?.trim()?.takeIf { it.isNotEmpty() } ?: packageName

        private fun describeTaintSource(
            source: String,
            ravenNames: Map<String, String> = emptyMap(),
            appName: (packageName: String) -> String? = { null },
        ): String =
            when {
                source.startsWith(TaintSources.PREFIX_FILE) ->
                    "It read an unreviewed note (${source.removePrefix(TaintSources.PREFIX_FILE)}) in this conversation"
                source.startsWith(TaintSources.PREFIX_TIMER) ->
                    "A timer set after outside text woke it (${source.removePrefix(TaintSources.PREFIX_TIMER)})"
                source.startsWith(TaintSources.PREFIX_NOTIFICATION) ->
                    "It read a notification from ${nameOfApp(source.removePrefix(TaintSources.PREFIX_NOTIFICATION), appName)} in this conversation"
                source.startsWith(TaintSources.PREFIX_SCREEN) ->
                    "It read what was on screen in ${nameOfApp(source.removePrefix(TaintSources.PREFIX_SCREEN), appName)} in this conversation"
                source == TaintSources.WEB_SEARCH -> "It read web search results in this conversation"
                source.startsWith(TaintSources.PREFIX_WEB) ->
                    "It read a web page (${source.removePrefix(TaintSources.PREFIX_WEB)}) in this conversation"
                source.startsWith(TaintSources.PREFIX_RAVEN) -> {
                    val senderId = source.removePrefix(TaintSources.PREFIX_RAVEN)
                    val senderName = ravenNames[senderId]?.takeIf { it.isNotBlank() }
                    if (senderName != null) {
                        "It received a message from $senderName in this conversation"
                    } else {
                        "It received a message from another raven in this conversation"
                    }
                }
                source.startsWith(TaintSources.PREFIX_SHARE) -> {
                    val origin = source.removePrefix(TaintSources.PREFIX_SHARE)
                    when (origin) {
                        "text" -> "It received shared text in this conversation"
                        "image" -> "It looked at a picture in this conversation"
                        else -> "It received something shared ($origin) in this conversation"
                    }
                }
                source == TaintSources.CONTACTS -> "It read contacts in this conversation"
                source == TaintSources.CALENDAR -> "It read your calendar in this conversation"
                source == TaintSources.UNLABELED -> "It read something from outside in this conversation"
                else -> "It read outside text ($source) in this conversation"
            }

        /** What the person calls [source], inside a sentence: "a picture", "your calendar". */
        internal fun shortTaintLabel(
            source: String,
            ravenNames: Map<String, String> = emptyMap(),
            appName: (packageName: String) -> String? = { null },
        ): String =
            when {
                source.startsWith(TaintSources.PREFIX_FILE) -> source.removePrefix(TaintSources.PREFIX_FILE)
                source.startsWith(TaintSources.PREFIX_TIMER) -> "the timer ${source.removePrefix(TaintSources.PREFIX_TIMER)}"
                source.startsWith(TaintSources.PREFIX_NOTIFICATION) ->
                    "a notification from ${nameOfApp(source.removePrefix(TaintSources.PREFIX_NOTIFICATION), appName)}"
                source.startsWith(TaintSources.PREFIX_SCREEN) ->
                    "what was on screen in ${nameOfApp(source.removePrefix(TaintSources.PREFIX_SCREEN), appName)}"
                source == TaintSources.WEB_SEARCH -> "web search results"
                source.startsWith(TaintSources.PREFIX_WEB) -> source.removePrefix(TaintSources.PREFIX_WEB)
                source.startsWith(TaintSources.PREFIX_RAVEN) -> {
                    val senderId = source.removePrefix(TaintSources.PREFIX_RAVEN)
                    ravenNames[senderId]?.takeIf { it.isNotBlank() } ?: "another raven"
                }
                source.startsWith(TaintSources.PREFIX_SHARE) -> {
                    val origin = source.removePrefix(TaintSources.PREFIX_SHARE)
                    when (origin) {
                        "text" -> "shared text"
                        "image" -> "a picture"
                        else -> "shared from $origin"
                    }
                }
                source == TaintSources.CONTACTS -> "your contacts"
                source == TaintSources.CALENDAR -> "your calendar"
                source == TaintSources.UNLABELED -> "something from outside"
                else -> source
            }

        /** [text], cut to [limit] characters with a note of how much more there is. */
        fun clip(text: String, limit: Int): String =
            if (text.length <= limit) text
            else text.take(limit) + "… (${text.length - limit} more characters)"

        private fun imageFailed(text: String) =
            ToolExecutionResult(text, isError = true, provenance = Provenance.Trusted)

        /**
         * What a tool call does, for the person: "Save memory/tea.md". It names the action, not its
         * outcome, so it reads right while the step runs or waits for approval, and after it fails;
         * the row's icon says which.
         */
        fun stepTitle(
            tool: String,
            argumentsJson: String,
            ravenNames: Map<String, String> = emptyMap(),
        ): String {
            val args = jsonFields(argumentsJson)
            val title =
                when (tool) {
                    "read" -> "Read ${args.text("path")}"
                    "write" -> "Save ${args.text("path")}"
                    "edit" -> "Edit ${args.text("path")}"
                    "glob" -> "Look for ${args.text("pattern")}"
                    "grep" -> "Search for “${args.text("pattern")}”"
                    "sh" -> "Run ${args.text("command")}"
                    "set_timer" -> "Set timer “${args.text("label")}”"
                    "list_timers" -> "Check timers"
                    "cancel_timer" -> "Cancel timer ${args.text("id")}"
                    InterAgentTools.TOOL_SEND_TO_RAVEN -> {
                        val targetId = args.text("to_raven_id").trim()
                        val targetName = ravenNames[targetId]?.takeIf { it.isNotBlank() } ?: targetId
                        if (targetName.isNotBlank()) "Messaged $targetName" else "Messaged a raven"
                    }
                    WebSearchTools.TOOL_WEB_SEARCH -> "Search the web for “${args.text("query")}”"
                    "set_alarm" -> "Set alarm ${clockTime(args)}"
                    "set_countdown" -> "Countdown ${duration(args.number("seconds"))}"
                    "insert_calendar_event" -> "Draft event “${args.text("title")}”"
                    "compose_email" -> "Draft email"
                    "share_text" -> "Share text"
                    "dial_number" -> "Fill in dialer"
                    "open_maps" -> "Open maps"
                    "open_app" -> "Open ${args.text("name")}"
                    "open_settings" -> "Open ${args.text("page")} settings"
                    "get_location" -> "Check location"
                    "search_contacts" -> {
                        val query = args.text("query")
                        if (query.isNotBlank()) "Search contacts for “$query”" else "Search contacts"
                    }
                    "list_calendar_events" -> {
                        val range = formatCalendarRange(args.text("from"), args.text("to"))
                        if (range != null) "Check calendar ($range)" else "Check calendar"
                    }
                    "list_notifications" -> {
                        val app = args.text("app").trim()
                        if (app.isNotEmpty()) "Check $app notifications" else "Check notifications"
                    }
                    "triage_notifications" -> "Sort notifications"
                    "read_notification" -> "Read notifications"
                    "reply_notification" -> "Reply to notification"
                    else -> "Use $tool"
                }
            return title.replace('\n', ' ').take(TITLE_LIMIT)
        }

        /**
         * Title and summary for an intent tool's approval (`RAVEN-R8.md` §5), or `null` for any
         * other tool. Each says which app opens, since the person confirms there too.
         */
        private fun intentApproval(tool: String, args: Map<String, JsonValue>): Pair<String, String>? =
            when (tool) {
                "set_alarm" -> {
                    val days = (args["days"] as? JsonValue.Arr)?.elements.orEmpty()
                        .mapNotNull { (it as? JsonValue.Str)?.value?.lowercase()?.replaceFirstChar(Char::uppercaseChar)?.take(3) }
                    val details = listOfNotNull(args.text("label").ifBlank { null }?.let { "“$it”" }, days.joinToString(" ").ifBlank { null })
                    "Set an alarm for ${clockTime(args)}?" to
                        (details + "The clock app adds it and shows it.").joinToString(" · ")
                }
                "set_countdown" ->
                    "Start a ${duration(args.number("seconds"))} countdown?" to "The clock app starts it and shows it."
                "insert_calendar_event" ->
                    "Draft “${clip(args.text("title"), SUMMARY_LIMIT / 2)}”?" to
                        listOf(args.text("start"), args.text("location"))
                            .filter { it.isNotBlank() }
                            .plus("Opens your calendar to review and save.")
                            .joinToString(" · ")
                "compose_email" -> {
                    val to = (args["to"] as? JsonValue.Arr)?.elements.orEmpty().mapNotNull { (it as? JsonValue.Str)?.value }
                    "Draft an email to ${to.joinToString(", ").ifBlank { "no one yet" }}?" to
                        clip(listOf(args.text("subject"), args.text("body")).filter { it.isNotBlank() }.joinToString(" — "), SUMMARY_LIMIT)
                            .ifBlank { "Opens your email app with an empty draft." }
                }
                "share_text" -> "Share this text?" to clip(args.text("text"), SUMMARY_LIMIT)
                "dial_number" ->
                    "Fill in the dialer with ${args.text("number")}?" to "Opens the dialer. You place the call yourself."
                "open_maps" -> {
                    val query = args.text("query")
                    val place =
                        if (query.isNotBlank()) "“${clip(query, SUMMARY_LIMIT / 2)}”"
                        else "${args.number("latitude")}, ${args.number("longitude")}"
                    "Open maps for $place?" to "Opens your maps app."
                }
                "open_app" -> "Open ${clip(args.text("name"), SUMMARY_LIMIT / 2)}?" to "Opens the app on screen."
                "open_settings" -> "Open ${args.text("page")} settings?" to "Opens Android's settings."
                else -> null
            }

        /**
         * Title and summary for a device-data read tool's approval (`RAVEN-R8.md` §6), or `null`
         * for any other tool.
         */
        private fun deviceDataApproval(
            tool: String,
            args: Map<String, JsonValue>,
        ): Pair<String, String>? =
            when (tool) {
                "get_location" -> {
                    val precision = if (args.text("precision") == "precise") "precise" else "approximate"
                    "Check your location?" to "Reads your $precision location while Raven is open."
                }
                "search_contacts" -> {
                    val query = args.text("query")
                    val title =
                        if (query.isNotBlank()) "Search contacts for “${clip(query, SUMMARY_LIMIT / 2)}”?"
                        else "Search your contacts?"
                    title to "Reads matching names, phone numbers, and emails from your contacts."
                }
                "list_calendar_events" -> {
                    val range = formatCalendarRange(args.text("from"), args.text("to"))
                    val title =
                        if (range != null) "Read your calendar for $range?"
                        else "Read your calendar?"
                    title to "Reads event titles, times, locations, and short descriptions in this range."
                }
                else -> null
            }

        /**
         * Title and summary for a notification tool's approval (`RAVEN-R8.md` §3.4), or `null` for
         * any other tool. `reply_notification` always shows the exact reply text (clipped like
         * other summaries) so the person sees what will be sent before confirming.
         */
        private fun notificationApproval(
            tool: String,
            args: Map<String, JsonValue>,
            notificationAppLabel: String?,
        ): Pair<String, String>? =
            when (tool) {
                "list_notifications" -> {
                    val app = args.text("app").trim()
                    val title =
                        if (app.isNotEmpty()) "Check ${clip(app, SUMMARY_LIMIT / 2)} notifications?"
                        else "Check your notifications?"
                    title to "Lists recent notifications from apps you allowed (app name and time only, not message text)."
                }
                "triage_notifications" ->
                    "Sort your notifications?" to
                        "Checks recent notifications from allowed apps to find what's urgent."
                "read_notification" -> {
                    val count = (args["ids"] as? JsonValue.Arr)?.elements?.size ?: 0
                    val title =
                        when {
                            count == 1 -> "Read a notification?"
                            count > 1 -> "Read $count notifications?"
                            else -> "Read your notifications?"
                        }
                    title to "Reads titles and message text of recent notifications from allowed apps."
                }
                "reply_notification" -> {
                    val target =
                        notificationAppLabel
                            ?.let(NotificationTools::capAppLabel)
                            ?.takeIf { it.isNotEmpty() }
                    val title = if (target != null) "Reply to $target?" else "Reply to notification?"
                    // The whole reply, never clipped: the person confirms with biometrics in their
                    // own name, so a harmless opening must not hide the rest of a long message.
                    // The tool's schema caps replies at NotificationTools.MAX_REPLY_LENGTH.
                    val replyText = args.text("text")
                    val summary =
                        if (replyText.isNotBlank()) clip(replyText, NotificationTools.MAX_REPLY_LENGTH)
                        else "Sends an inline reply to this notification."
                    title to summary
                }
                else -> null
            }

        private fun formatCalendarRange(fromRaw: String, toRaw: String): String? {
            val from = parseCalendarDate(fromRaw) ?: return null
            val to = parseCalendarDate(toRaw) ?: return null
            val monthDay = DateTimeFormatter.ofPattern("MMM d", Locale.US)
            val monthDayYear = DateTimeFormatter.ofPattern("MMM d, yyyy", Locale.US)
            return when {
                from == to -> monthDay.format(from)
                from.year == to.year && from.month == to.month ->
                    "${monthDay.format(from)}–${to.dayOfMonth}"
                from.year == to.year -> "${monthDay.format(from)}–${monthDay.format(to)}"
                else -> "${monthDayYear.format(from)}–${monthDayYear.format(to)}"
            }
        }

        private fun parseCalendarDate(raw: String): LocalDate? {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return null
            return runCatching { OffsetDateTime.parse(trimmed).toLocalDate() }.getOrNull()
                ?: runCatching { LocalDateTime.parse(trimmed).toLocalDate() }.getOrNull()
                ?: runCatching { LocalDate.parse(trimmed) }.getOrNull()
        }

        private fun clockTime(args: Map<String, JsonValue>): String {
            val hour = args.number("hour").toIntOrNull() ?: 0
            val minute = args.number("minute").toIntOrNull() ?: 0
            return "%02d:%02d".format(java.util.Locale.ROOT, hour, minute)
        }

        private fun duration(rawSeconds: String): String {
            val seconds = rawSeconds.toIntOrNull() ?: return "$rawSeconds s"
            val h = seconds / 3600
            val m = seconds % 3600 / 60
            val s = seconds % 60
            return listOfNotNull(
                    h.takeIf { it > 0 }?.let { "$it h" },
                    m.takeIf { it > 0 }?.let { "$it min" },
                    s.takeIf { it > 0 }?.let { "$it s" },
                )
                .joinToString(" ")
        }

        private fun Map<String, JsonValue>.number(key: String): String =
            (this[key] as? JsonValue.Number)?.raw.orEmpty()

        private fun jsonFields(json: String): Map<String, JsonValue> =
            ((JsonParser.parse(json) as? ParseResult.Success)?.value as? JsonValue.Obj)
                ?.fields
                .orEmpty()

        private fun Map<String, JsonValue>.text(key: String): String =
            (this[key] as? JsonValue.Str)?.value.orEmpty()

        /** Extracts `<label>` from `AgentRunner`'s `"[Timer: <label>] ..."` system note text. */
        internal fun parseTimerLabel(noteText: String): String? {
            if (!noteText.startsWith(TIMER_NOTE_PREFIX)) return null
            val rest = noteText.removePrefix(TIMER_NOTE_PREFIX)
            val end = rest.indexOf(']')
            if (end <= 0) return null
            return rest.substring(0, end).trim().ifEmpty { null }
        }

        private const val TIMER_NOTE_PREFIX = "[Timer: "

        fun chatErrorKind(kind: ModelErrorKind?): ChatErrorKind =
            when (kind) {
                ModelErrorKind.Auth -> ChatErrorKind.Auth
                ModelErrorKind.Credits -> ChatErrorKind.Credits
                ModelErrorKind.RateLimit -> ChatErrorKind.RateLimit
                ModelErrorKind.InvalidRequest -> ChatErrorKind.InvalidRequest
                ModelErrorKind.Network -> ChatErrorKind.Network
                ModelErrorKind.Refused -> ChatErrorKind.Refusal
                ModelErrorKind.Server,
                null -> ChatErrorKind.Server
            }
    }
}
