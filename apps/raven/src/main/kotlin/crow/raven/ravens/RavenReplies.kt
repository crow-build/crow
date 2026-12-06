package crow.raven.ravens

import crow.agent.AgentEvent
import crow.agent.AgentEventLog
import crow.agent.AgentProfile
import crow.agent.AgentRunResult
import crow.agent.AgentRunStatus
import crow.agent.AgentRunner
import crow.agent.AgentTool
import crow.agent.AgentToolRegistry
import crow.agent.FileAgentEventLog
import crow.agent.FileAgentInbox
import crow.agent.InboxEvent
import crow.agent.ModelErrorKind
import crow.agent.ModelProvider
import crow.agent.ModelStreamEvent
import crow.agent.OpenRouterProvider
import crow.agent.PendingApproval
import crow.agent.Provenance
import crow.agent.ToolCallContext
import crow.agent.ToolExecutionResult
import crow.agent.ToolRisk
import crow.agent.WorkspaceTools
import crow.raven.backend.BackendModelProvider
import crow.raven.backend.ChatBackends
import crow.raven.backend.ChatRequest
import crow.raven.backend.ImageEvent
import crow.raven.backend.ImageRequest
import crow.raven.conversation.LiveMessage
import crow.raven.conversation.Replier
import crow.raven.conversation.ReplyApproval
import crow.raven.conversation.Turns
import crow.raven.conversation.events
import crow.raven.data.BackendMode
import crow.raven.data.ChatErrorKind
import crow.raven.data.ChatKeys
import crow.raven.data.ChatSettings
import crow.raven.data.ImageStore
import crow.raven.data.MediaItem
import crow.raven.data.MessageRole
import crow.raven.data.MessageStatus
import crow.raven.data.ReplyStep
import crow.raven.data.StepState
import crow.schema.JsonParser
import crow.schema.JsonValue
import crow.schema.ParseResult
import crow.schema.Schema
import crow.schema.Schemas
import crow.signals.Read
import crow.signals.signal
import java.io.File
import java.util.UUID
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.SendChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Replies in a raven's conversation on `crow-agent` (`RAVEN.md` R5c): the raven's [AgentRunner]
 * over the durable log and inbox in its home, with its workspace tools (its memory, and `USER.md`,
 * which only the primary may change) and `generate_image`. One reply runs at a time ([Replier]).
 *
 * The run works on [io]. What it streams and does comes back through a channel and is applied on
 * [scope]'s thread, so a reply's signals only change there. What the person sees is still the app's
 * message store; the log is what the model sees, which is why a Retry is a note in the log rather
 * than a rewrite of it.
 *
 * A reply cut off by a killed process is stopped, not resumed, when the raven next replies: the
 * screen already shows it as stopped. Resuming comes with background runs (R6).
 */
public class RavenReplies(
    private val ravens: Ravens,
    private val settings: ChatSettings,
    private val keys: ChatKeys,
    private val backends: ChatBackends,
    /** Where images are kept; `null` means ravens are never offered `generate_image`. */
    private val images: ImageStore?,
    private val scope: CoroutineScope,
    private val io: CoroutineContext = Dispatchers.IO,
    private val clock: () -> Long = System::currentTimeMillis,
    private val ids: () -> String = { UUID.randomUUID().toString() },
    /** The model provider for each backend mode; tests pass a scripted one. */
    providers: ((BackendMode) -> ModelProvider)? = null,
) : Replier, AutoCloseable {
    private val providerFor: (BackendMode) -> ModelProvider =
        providers
            ?: run {
                val openRouter = OpenRouterProvider({ keys.openRouter.getKey() })
                val fake = BackendModelProvider(backends.fakeChat)
                ({ mode -> if (mode == BackendMode.Fake) fake else openRouter })
            }
    private val running = signal(false)

    /** Each raven's log, by raven id; touched only on [scope]'s thread. */
    private val logs = HashMap<String, RavenLog>()

    /** The reply in progress; touched only on [scope]'s thread. */
    private var active: Active? = null

    override val isRunning: Read<Boolean>
        get() = running

    /**
     * One reply's state, so a cancelled reply still finishing on [io] only ever touches its own.
     * Everything but [runner] lives on [scope]'s thread.
     */
    private class Active(val reply: LiveMessage, val persist: (LiveMessage) -> Unit) {
        var job: Job? = null
        var log: RavenLog? = null

        /** Set on [io] once the log is open. */
        @Volatile var runner: AgentRunner? = null

        /** The person's answer to the approval shown: set while the card shows, and only then. */
        var answer: CompletableDeferred<Boolean>? = null
    }

    override fun start(
        reply: LiveMessage,
        history: List<LiveMessage>,
        persist: (LiveMessage) -> Unit,
    ) {
        stop()
        val active = Active(reply, persist)
        this.active = active
        running.value = true
        // Lazy, so `job` names this reply before its body can run (whatever the dispatcher).
        val started =
            scope.launch(start = CoroutineStart.LAZY) {
                try {
                    run(active, history)
                } catch (e: CancellationException) {
                    // Our Stop, or the app's scope going away: its close() stops the reply before
                    // this can run (it resumes on the scope's thread).
                    throw e
                } catch (e: Exception) {
                    // A broken log or an I/O error: the reply fails where the person can retry it,
                    // instead of staying "streaming" or taking the app down.
                    end(active)
                    reply.fail(ChatErrorKind.Server, "Something went wrong (${e.message ?: e::class.simpleName}). Please retry.")
                } finally {
                    // stop() settles a stopped reply itself; an unexpected failure still settles.
                    if (this@RavenReplies.active === active) settle()
                }
            }
        active.job = started
        started.start()
    }

    override fun stop() {
        val active = active ?: return
        // A wake-up in progress records the Stop, with what it had streamed, on its own thread.
        active.runner?.requestStop()
        active.job?.cancel()
        // A run still open after the reply's last work (paused for approval, or cut off before it
        // could see the request) ends next on its raven's queue, before anything after it.
        active.log?.let { log -> queue(log) { active.runner?.stop() } }
        val reply = active.reply
        if (reply.status.peek() == MessageStatus.Streaming) reply.status.value = MessageStatus.Stopped
        end(active)
        settle()
    }

    override fun answer(approved: Boolean) {
        val active = active ?: return
        val waiting = active.answer ?: return
        active.answer = null
        active.reply.approval.value = null
        waiting.complete(approved)
    }

    override fun startFresh(conversationId: String) {
        val ravenId = Ravens.ravenIdOf(conversationId) ?: return
        val profile = ravens.list.peek().firstOrNull { it.id == ravenId } ?: return
        stop()
        val log = logFor(ravenId)
        val config = config(profile)
        queue(log) { runnerFor(config, log, log.events(), sink = null).startFresh() }
    }

    /** Closes the raven's log once the work queued on it is done, then calls [then]. */
    override fun forget(conversationId: String, then: () -> Unit) {
        // Its reply, if any, was stopped when the conversation closed.
        val log = Ravens.ravenIdOf(conversationId)?.let(logs::remove)
        if (log == null) return then()
        val closing = queue(log) { log.close() }
        scope.launch(NonCancellable + io) {
            closing.join()
            then()
        }
    }

    /** Stops a running reply when the graph closes (saving it), then closes the logs. */
    override fun close() {
        stop()
        for (log in logs.values) queue(log) { log.close() }
        logs.clear()
    }

    /**
     * Runs [work] on [io] after everything queued on [log] before it, and before anything queued
     * after, whether or not the reply that asked is cancelled. Called on [scope]'s thread, which is
     * what orders the queue. Does nothing once the log is closed; a failure here leaves the log for
     * the next reply, which shows it.
     */
    private fun queue(log: RavenLog, work: suspend () -> Unit): Job =
        log.enqueue { before ->
            // Not the scope's child: closing the app's graph cancels its scope, and the logs still
            // close and a paused run still ends. On io throughout: it never touches the app's
            // signals, and the app's thread may have stopped by the time it runs.
            scope.launch(NonCancellable + io) {
                before?.join()
                try {
                    if (!log.closed) work()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // Nothing to show it on; the log stays as it was.
                }
            }
        }

    /**
     * A reply's turn on [log]'s queue: like [queue], but cancelled with the reply (which still waits
     * for the work before it) and failing it when [work] fails.
     */
    private suspend fun <T> CoroutineScope.onLog(log: RavenLog, work: suspend () -> T): T {
        val turn =
            log.enqueue { before ->
                // On io throughout, so the turn ends (and the next can start) without the app's
                // thread, which may have stopped. Atomic: a turn cancelled before io starts it
                // still waits for the one before, or what's queued after would run alongside it.
                async(io, start = CoroutineStart.ATOMIC) {
                    // Its place in the queue holds even if the reply is cancelled while it waits.
                    withContext(NonCancellable) { before?.join() }
                    // A stopped reply leaves the log as it was.
                    ensureActive()
                    check(!log.closed) { "This raven's log is closed" }
                    work()
                }
            }
        return turn.await()
    }

    /** Ends what [active]'s reply showed as in progress: its approval, running steps and image wait. */
    private fun end(active: Active) {
        val reply = active.reply
        active.answer = null
        reply.approval.value = null
        reply.steps.value = reply.steps.peek().map { if (it.state == StepState.Running) it.copy(state = StepState.Failed) else it }
        reply.imageQueuePosition.value = null
        if (reply.image.peek() == null) reply.imagePrompt.value = null
    }

    private fun settle() {
        val settled = active ?: return
        active = null
        running.value = false
        settled.persist(settled.reply)
    }

    private suspend fun run(active: Active, history: List<LiveMessage>) {
        val reply = active.reply
        val ravenId = Ravens.ravenIdOf(reply.conversationId)
        val profile = ravens.list.peek().firstOrNull { it.id == ravenId }
        if (ravenId == null || profile == null) {
            reply.fail(ChatErrorKind.InvalidRequest, "This raven is gone.")
            return
        }
        val mode = settings.backend.peek()
        if (mode == BackendMode.OpenRouter && keys.openRouter.getKey().isBlank()) {
            reply.fail(
                ChatErrorKind.MissingKey,
                "Add your OpenRouter API key in Settings, or switch to FakeBackend for offline testing.",
            )
            return
        }
        val input = Input(history)
        val config = config(profile)
        val log = logFor(ravenId)
        active.log = log
        val updates = Channel<Update>(Channel.UNLIMITED)
        val onStream: (ModelStreamEvent) -> Unit = { updates.trySend(Update.Stream(it)) }
        coroutineScope {
            val applier = Applier(active)
            launch { for (update in updates) applier.apply(update) }
            try {
                // Each turn on the log waits for the work queued before it, so a stopped reply's last
                // writes, or Start fresh, land before this reply reads the log.
                var result =
                    onLog(log) {
                        val observed = ObservedLog(log.events()) { updates.trySend(Update.Logged(it)) }
                        val runner = runnerFor(config, log, observed, updates)
                        active.runner = runner
                        prepare(runner, log, input)
                        runner.runPending(onStream)
                    }
                val runner = checkNotNull(active.runner)
                while (result.status == AgentRunStatus.WaitingForApproval) {
                    // A paused result always names what it waits for.
                    val pending = checkNotNull(result.pendingApproval)
                    val approval = withContext(io) { approvalFor(profile.id, pending) }
                    val answered = CompletableDeferred<Boolean>()
                    updates.send(Update.Ask(approval, answered))
                    val approved = answered.await()
                    result =
                        onLog(log) {
                            runner.submitApproval(pending.approvalId, approved)
                            runner.runPending(onStream)
                        }
                }
                updates.send(Update.Finished(result))
            } finally {
                updates.close()
            }
        }
    }

    /** What a raven's runner is made with, read on [scope]'s thread. */
    private class Config(val profile: AgentProfile, val mode: BackendMode, val model: String, val effort: String)

    private fun config(profile: AgentProfile) =
        Config(profile, settings.backend.peek(), profile.model ?: settings.modelId.peek(), settings.effort.peek().apiValue)

    /**
     * Gets the log ready for this reply: ends a run a killed process left open, brings over the
     * conversation from before the raven ran on `crow-agent`, then queues what the person said that
     * the log doesn't have yet. On a Retry of a message the raven already saw, it queues a note
     * asking it to answer again, or, when Start fresh put that message out of its sight, the
     * message itself once more.
     */
    private fun prepare(runner: AgentRunner, log: RavenLog, input: Input) {
        if (runner.replayState().activeRunId != null) runner.stop()
        if (log.events().lastSeq() == 0L) importHistory(log.events(), input.earlier)
        val state = runner.replayState()
        // Oldest first: a message that failed before it reached the raven goes with the next one.
        // (A message still queued from a reply stopped before it ran is queued again: the runner
        // takes each id once.)
        val unsent = input.mine.drop(input.mine.indexOfLast { it.id in state.absorbedEventIds } + 1)
        val last = input.mine.lastOrNull()
        when {
            unsent.isNotEmpty() -> unsent.forEach { runner.sendUserMessage(it.text, id = it.id) }
            last != null && state.messages.size <= state.contextStart -> runner.sendUserMessage(last.text, id = ids())
            else ->
                log.inbox().enqueue(
                    InboxEvent.ExternalEvent(
                        id = ids(),
                        source = "app",
                        text = RETRY_NOTE,
                        provenance = Provenance.Trusted,
                        createdAtMillis = clock(),
                    )
                )
        }
    }

    /** The conversation from before ravens ran on `crow-agent`, as one finished run. */
    private fun importHistory(events: AgentEventLog, earlier: List<Past>) {
        if (earlier.isEmpty()) return
        val at = clock()
        events.append(AgentEvent.RunStarted(IMPORT_RUN, emptyList(), at))
        for (message in earlier) {
            when {
                message.role == MessageRole.User ->
                    events.append(AgentEvent.UserMessage(message.id, message.text, Provenance.Trusted, message.createdAtMs))
                message.complete && message.text.isNotBlank() ->
                    events.append(AgentEvent.AssistantMessage(IMPORT_RUN, message.text, timestampMillis = message.createdAtMs))
            }
        }
        events.append(AgentEvent.RunFinished(IMPORT_RUN, "", at))
    }

    private fun runnerFor(
        config: Config,
        log: RavenLog,
        events: AgentEventLog,
        sink: SendChannel<Update>?,
    ): AgentRunner {
        val profile = config.profile
        val directory = ravens.directory
        val home = directory.home(profile.id)
        val workspace =
            WorkspaceTools(
                home.workspace,
                directory.userFile,
                canWriteUser = profile.primary,
                trust = home.trust,
                userTrust = directory.userTrust,
            )
        val tools = workspace.all() + listOfNotNull(if (images != null && sink != null) ImageTool(sink) else null)
        return AgentRunner(
            agentId = profile.id,
            model = config.model,
            systemPrompt = "",
            provider = providerFor(config.mode),
            tools = AgentToolRegistry(tools),
            eventLog = events,
            inbox = log.inbox(),
            reasoningEffort = config.effort,
            maxTokens = ChatRequest.DEFAULT_MAX_TOKENS,
            systemPromptSource = { directory.prompt(profile.id) },
        )
    }

    private fun logFor(ravenId: String): RavenLog = logs.getOrPut(ravenId) { RavenLog(ravens.directory.home(ravenId).root) }

    /** What the approval card shows for [pending], and why it asks (`RAVEN-R5C.md` §3.4). */
    private fun approvalFor(ravenId: String, pending: PendingApproval): ReplyApproval {
        val args = jsonFields(pending.argumentsJson)
        val path = args.text("path")
        val (title, summary) =
            when (pending.toolName) {
                "write" -> "Save $path?" to clip(args.text("content"), SUMMARY_LIMIT)
                // Each side clipped on its own, so the new text always shows.
                "edit" ->
                    "Change $path?" to
                        "Replace “${clip(args.text("old"), SUMMARY_LIMIT / 2)}” with “${clip(args.text("new"), SUMMARY_LIMIT / 2)}”"
                IMAGE_TOOL -> "Make an image?" to clip(args.text("prompt"), SUMMARY_LIMIT)
                else -> "Let it use ${pending.toolName}?" to clip(pending.argumentsJson, SUMMARY_LIMIT)
            }
        val filesUntrusted = pending.tainted && ravens.directory.prompt(ravenId).untrusted
        val reason =
            when {
                !pending.tainted -> "It asks before this every time."
                filesUntrusted ->
                    "What it knows about you, or its memory, has text you haven't reviewed. " +
                        "Review it and save it to stop it asking."
                else -> "It read something from outside in this conversation. Start fresh to stop it asking."
            }
        return ReplyApproval(
            title,
            summary,
            reason,
            untrusted = pending.tainted,
            canStartFresh = pending.tainted && !filesUntrusted,
        )
    }

    /** Makes [prompt]'s image as [reply]'s; the result is what the raven is told. */
    private suspend fun makeImage(reply: LiveMessage, prompt: String): ToolExecutionResult {
        val store = images ?: return imageFailed("Images aren't available here.")
        if (reply.image.peek() != null) return imageFailed("This reply already has its image.")
        val mode = settings.backend.peek()
        val key = keys.fal.getKey()
        if (mode == BackendMode.OpenRouter && key.isBlank()) {
            return imageFailed("The person hasn't added an image key (fal) in Settings.")
        }
        val backend = if (mode == BackendMode.Fake) backends.fakeImage else backends.image
        val request = ImageRequest(key, settings.imageModel.peek().id, prompt, File(store.dir, "${reply.id}.png"))
        reply.imagePrompt.value = prompt
        var outcome = imageFailed("The image couldn't be made.")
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
                            prompt = prompt,
                            model = request.model,
                            width = event.width,
                            height = event.height,
                            path = event.file.absolutePath,
                            createdAtMs = clock(),
                        )
                    store.media.add(item)
                    reply.image.value = item
                    outcome = ToolExecutionResult("The image is made and shown to the person.", provenance = Provenance.Trusted)
                }
                // Fixed text: a refusal or error body may quote outside data.
                is ImageEvent.Refused -> outcome = imageFailed("The image model declined this prompt.")
                is ImageEvent.Failed ->
                    outcome = imageFailed("The image couldn't be made (${event.error.kind.name}). Retrying may work.")
            }
        }
        reply.imageQueuePosition.value = null
        if (reply.image.peek() == null) reply.imagePrompt.value = null
        return outcome
    }

    /** Applies a reply's updates, in order, on [scope]'s thread. */
    private inner class Applier(private val active: Active) {
        private val reply = active.reply
        private var thinkingStartedAtMs: Long? = null
        private var newTurn = false

        suspend fun apply(update: Update) {
            when (update) {
                is Update.Stream -> stream(update.event)
                is Update.Logged -> logged(update.event)
                // Answerable from when the card shows, and not before.
                is Update.Ask -> {
                    reply.approval.value = update.approval
                    active.answer = update.answered
                }
                is Update.MakeImage ->
                    update.result.complete(
                        try {
                            makeImage(reply, update.prompt)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            reply.imageQueuePosition.value = null
                            if (reply.image.peek() == null) reply.imagePrompt.value = null
                            imageFailed("The image couldn't be made.")
                        }
                    )
                is Update.Finished -> finish(update.result)
            }
        }

        private fun stream(event: ModelStreamEvent) {
            when (event) {
                is ModelStreamEvent.ReasoningDelta ->
                    if (event.text.isNotEmpty()) {
                        if (thinkingStartedAtMs == null) thinkingStartedAtMs = clock()
                        reply.thinking.value += event.text
                    }
                is ModelStreamEvent.TextDelta ->
                    if (event.text.isNotEmpty()) {
                        finishThinking()
                        // A reply written across tool calls reads as paragraphs, not one run-on line.
                        if (newTurn && reply.text.peek().isNotEmpty()) reply.text.value += "\n\n"
                        newTurn = false
                        reply.text.value += event.text
                    }
                is ModelStreamEvent.Completed -> {
                    // Thinking ends with the turn, so a wait for a tool or the person isn't counted.
                    finishThinking()
                    newTurn = true
                }
            }
        }

        private fun logged(event: AgentEvent) {
            when (event) {
                // An image shows its own progress, under the text.
                is AgentEvent.ToolCallRequested ->
                    if (event.toolName != IMAGE_TOOL) {
                        reply.steps.value += ReplyStep(stepTitle(event.toolName, event.argumentsJson), StepState.Running, event.callId)
                    }
                is AgentEvent.ToolResult -> {
                    val steps = reply.steps.peek()
                    val i = steps.indexOfLast { it.callId == event.callId && it.state == StepState.Running }
                    if (i >= 0) {
                        val state = if (event.isError) StepState.Failed else StepState.Done
                        reply.steps.value = steps.toMutableList().also { it[i] = it[i].copy(state = state) }
                    }
                }
                else -> Unit
            }
        }

        private fun finish(result: AgentRunResult) {
            finishThinking()
            when (result.status) {
                AgentRunStatus.Completed -> {
                    if (reply.text.peek().isEmpty()) reply.text.value = result.finalText.orEmpty()
                    reply.errorKind.value = null
                    reply.errorMessage.value = null
                    reply.status.value = MessageStatus.Complete
                }
                AgentRunStatus.Stopped -> reply.status.value = MessageStatus.Stopped
                AgentRunStatus.Failed ->
                    if (result.errorKind == ModelErrorKind.Refused) {
                        // A refusal can land mid-reply; the partial text before it is not an answer.
                        reply.text.value = ""
                        reply.fail(
                            ChatErrorKind.Refusal,
                            result.error?.takeIf { it.isNotBlank() } ?: Turns.refusalMessage(null, null),
                            MessageStatus.Refused,
                        )
                    } else {
                        reply.fail(chatErrorKind(result.errorKind), result.error ?: "The reply failed. Please retry.")
                    }
                else -> reply.fail(ChatErrorKind.InvalidRequest, "Nothing to send yet.")
            }
        }

        private fun finishThinking() {
            val started = thinkingStartedAtMs ?: return
            if (reply.thinkingDurationSeconds.peek() == null) {
                reply.thinkingDurationSeconds.value = ((clock() - started) / 1000L).toInt().coerceAtLeast(0)
            }
        }
    }

    /**
     * `generate_image`: makes the image for the reply being written, on the app's thread. Its
     * results are fixed text, so they never taint the run.
     */
    private class ImageTool(private val sink: SendChannel<Update>) : AgentTool<ImageArgs> {
        override val name = IMAGE_TOOL
        override val description =
            "Creates an image with an image model and shows it to the person in your reply. Call it whenever " +
                "they ask for a picture, photo, drawing, illustration, logo, wallpaper or any other visual. " +
                "Write one detailed prompt: subject, setting, style, lighting and composition. One image per reply."
        override val parameters: Schema<ImageArgs> =
            Schemas.objectOf {
                field("prompt", ImageArgs::prompt, Schemas.string().nonBlank())
                construct { m -> ImageArgs(m["prompt"] as String) }
            }

        // It spends the person's credits and sends the prompt out: it asks when the run is tainted.
        override val risk = ToolRisk.SideEffect

        override suspend fun execute(args: ImageArgs, context: ToolCallContext): ToolExecutionResult {
            val result = CompletableDeferred<ToolExecutionResult>()
            sink.send(Update.MakeImage(args.prompt.trim(), result))
            return result.await()
        }
    }

    private data class ImageArgs(val prompt: String)

    /** A reply's input, read on the app's thread before the run moves to [io]. */
    private class Input(history: List<LiveMessage>) {
        /** Everything before the message being answered: what a first run brings over. */
        val earlier: List<Past> = history.dropLast(1).map(::Past)

        /** What the person said, oldest first. */
        val mine: List<Past> = history.filter { it.role == MessageRole.User }.map(::Past)
    }

    private class Past(message: LiveMessage) {
        val id = message.id
        val role = message.role
        val text = message.text.peek()
        val complete = message.status.peek() == MessageStatus.Complete
        val createdAtMs = message.createdAtMs
    }

    private sealed interface Update {
        class Stream(val event: ModelStreamEvent) : Update

        class Logged(val event: AgentEvent) : Update

        class Ask(val approval: ReplyApproval, val answered: CompletableDeferred<Boolean>) : Update

        class MakeImage(val prompt: String, val result: CompletableDeferred<ToolExecutionResult>) : Update

        class Finished(val result: AgentRunResult) : Update
    }

    /**
     * One raven's log and inbox in [root], opened on first use. Everything that touches them takes a
     * turn on its queue (and runs on [io]), one at a time in the order asked: replies, Stop's last
     * writes, Start fresh, closing.
     */
    private class RavenLog(private val root: File) {
        /** The last turn queued; touched only on [scope]'s thread. */
        private var tail: Job? = null

        @Volatile var closed = false
            private set
        private var events: FileAgentEventLog? = null
        private var inbox: FileAgentInbox? = null

        /** Queues the turn [start] makes, given the turn before it to wait for. */
        fun <J : Job> enqueue(start: (before: Job?) -> J): J = start(tail).also { tail = it }

        fun events(): FileAgentEventLog = events ?: FileAgentEventLog(File(root, "events.wal")).also { events = it }

        fun inbox(): FileAgentInbox = inbox ?: FileAgentInbox(File(root, "inbox")).also { inbox = it }

        fun close() {
            closed = true
            try {
                events?.close()
            } finally {
                inbox?.close()
            }
        }
    }

    /** [log], telling [observe] what each append recorded (on the appending thread). */
    private class ObservedLog(
        private val log: AgentEventLog,
        private val observe: (AgentEvent) -> Unit,
    ) : AgentEventLog by log {
        override fun append(event: AgentEvent): Long = log.append(event).also { observe(event) }
    }

    internal companion object {
        const val IMAGE_TOOL: String = "generate_image"

        /** What a Retry tells the raven: the person wants another answer to what they last said. */
        const val RETRY_NOTE: String = "The person asked you to answer again."

        private const val IMPORT_RUN = "import"
        private const val SUMMARY_LIMIT = 600
        private const val TITLE_LIMIT = 80

        /** [text], cut to [limit] characters with a note of how much more there is. */
        fun clip(text: String, limit: Int): String =
            if (text.length <= limit) text else text.take(limit) + "… (${text.length - limit} more characters)"

        private fun imageFailed(text: String) = ToolExecutionResult(text, isError = true, provenance = Provenance.Trusted)

        /**
         * What a tool call does, for the person: "Save memory/tea.md". It names the action, not its
         * outcome, so it reads right while the step runs or waits for approval, and after it fails;
         * the row's icon says which.
         */
        fun stepTitle(tool: String, argumentsJson: String): String {
            val args = jsonFields(argumentsJson)
            val title =
                when (tool) {
                    "read" -> "Read ${args.text("path")}"
                    "write" -> "Save ${args.text("path")}"
                    "edit" -> "Edit ${args.text("path")}"
                    "glob" -> "Look for ${args.text("pattern")}"
                    "grep" -> "Search for “${args.text("pattern")}”"
                    else -> "Use $tool"
                }
            return title.replace('\n', ' ').take(TITLE_LIMIT)
        }

        private fun jsonFields(json: String): Map<String, JsonValue> =
            ((JsonParser.parse(json) as? ParseResult.Success)?.value as? JsonValue.Obj)?.fields.orEmpty()

        private fun Map<String, JsonValue>.text(key: String): String = (this[key] as? JsonValue.Str)?.value.orEmpty()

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
