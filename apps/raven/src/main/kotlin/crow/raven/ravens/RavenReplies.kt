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
import java.io.Closeable
import java.io.File
import java.util.UUID
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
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
    private val logs = HashMap<String, RavenLog>()
    /**
     * The person's answer to the approval shown. The card only shows while the run waits on this, so
     * an answer always has a taker.
     */
    private val answers = Channel<Boolean>(Channel.CONFLATED)
    private var job: Job? = null

    /** The last reply's or Start fresh's work: the next waits for it, so one touches a log at once. */
    private var previous: Job? = null
    private var runner: AgentRunner? = null
    private var reply: LiveMessage? = null
    private var persist: ((LiveMessage) -> Unit)? = null

    override val isRunning: Read<Boolean>
        get() = running

    override fun start(
        reply: LiveMessage,
        history: List<LiveMessage>,
        persist: (LiveMessage) -> Unit,
    ) {
        stop()
        this.reply = reply
        this.persist = persist
        running.value = true
        val before = previous
        // Lazy, so `job` names this reply before its body can run (whatever the dispatcher).
        val started =
            scope.launch(start = CoroutineStart.LAZY) {
                try {
                    // A stopped reply finishes recording its Stop before this one reads the log.
                    before?.join()
                    run(reply, history)
                } finally {
                    // stop() settles a stopped reply itself; an unexpected failure still settles.
                    if (job === coroutineContext[Job]) settle()
                }
            }
        job = started
        previous = started
        started.start()
    }

    override fun stop() {
        val current = reply ?: return
        runner?.stop()
        job?.cancel()
        if (current.status.peek() == MessageStatus.Streaming) current.status.value = MessageStatus.Stopped
        current.approval.value = null
        current.steps.value = current.steps.peek().map { if (it.state == StepState.Running) it.copy(state = StepState.Failed) else it }
        settle()
    }

    override fun answer(approved: Boolean) {
        val current = reply ?: return
        if (current.approval.peek() == null) return
        current.approval.value = null
        answers.trySend(approved)
    }

    override fun startFresh(conversationId: String) {
        val ravenId = Ravens.ravenIdOf(conversationId) ?: return
        val profile = ravens.list.peek().firstOrNull { it.id == ravenId } ?: return
        stop()
        val before = previous
        val log = logFor(ravenId)
        val runner = runnerFor(profile, settings.backend.peek(), log, log.events, sink = null)
        previous =
            scope.launch {
                before?.join()
                withContext(io) { runner.startFresh() }
            }
    }

    override fun forget(conversationId: String) {
        // Its reply, if any, was stopped when the conversation closed.
        val ravenId = Ravens.ravenIdOf(conversationId) ?: return
        logs.remove(ravenId)?.close()
    }

    /** Stops a running reply when the graph closes (saving it), then closes the logs. */
    override fun close() {
        stop()
        logs.values.forEach { it.close() }
        logs.clear()
    }

    private fun settle() {
        val settled = reply ?: return
        val save = persist
        job = null
        runner = null
        reply = null
        persist = null
        running.value = false
        save?.invoke(settled)
    }

    private suspend fun run(reply: LiveMessage, history: List<LiveMessage>) {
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
        val log = logFor(ravenId)
        val updates = Channel<Update>(Channel.UNLIMITED)
        val runner = runnerFor(profile, mode, log, ObservedLog(log.events) { updates.trySend(Update.Logged(it)) }, updates)
        this.runner = runner
        val onStream: (ModelStreamEvent) -> Unit = { updates.trySend(Update.Stream(it)) }
        coroutineScope {
            val applier = Applier(reply)
            launch { for (update in updates) applier.apply(update) }
            try {
                var result =
                    withContext(io) {
                        prepare(runner, log, input)
                        runner.runPending(onStream)
                    }
                while (result.status == AgentRunStatus.WaitingForApproval) {
                    // A paused result always names what it waits for.
                    val pending = checkNotNull(result.pendingApproval)
                    updates.send(Update.Ask(withContext(io) { approvalFor(profile.id, pending) }))
                    runner.submitApproval(pending.approvalId, answers.receive())
                    result = withContext(io) { runner.runPending(onStream) }
                }
                updates.send(Update.Finished(result))
            } finally {
                updates.close()
            }
        }
    }

    /**
     * Gets the log ready for this reply: ends a run a killed process left open, brings over the
     * conversation from before the raven ran on `crow-agent`, then queues the person's message, or,
     * on a Retry of a message the raven already saw, a note asking it to answer again.
     */
    private fun prepare(runner: AgentRunner, log: RavenLog, input: Input) {
        if (runner.replayState().activeRunId != null) runner.stop()
        if (log.events.lastSeq() == 0L) importHistory(log.events, input.earlier)
        val last = input.last
        // A message still queued from a reply stopped before it ran is queued again: the runner
        // takes each id once.
        if (last != null && last.id !in runner.replayState().absorbedEventIds) {
            runner.sendUserMessage(last.text, id = last.id)
        } else {
            log.inbox.enqueue(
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
        profile: AgentProfile,
        mode: BackendMode,
        log: RavenLog,
        events: AgentEventLog,
        sink: SendChannel<Update>?,
    ): AgentRunner {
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
            model = profile.model ?: settings.modelId.peek(),
            systemPrompt = "",
            provider = providerFor(mode),
            tools = AgentToolRegistry(tools),
            eventLog = events,
            inbox = log.inbox,
            reasoningEffort = settings.effort.peek().apiValue,
            maxTokens = ChatRequest.DEFAULT_MAX_TOKENS,
            systemPromptSource = { directory.prompt(profile.id) },
        )
    }

    private fun logFor(ravenId: String): RavenLog =
        logs.getOrPut(ravenId) {
            val root = ravens.directory.home(ravenId).root
            RavenLog(FileAgentEventLog(File(root, "events.wal")), FileAgentInbox(File(root, "inbox")))
        }

    /** What the approval card shows for [pending], and why it asks (`RAVEN-R5C.md` §3.4). */
    private fun approvalFor(ravenId: String, pending: PendingApproval): ReplyApproval {
        val args = jsonFields(pending.argumentsJson)
        val path = args.text("path")
        val (title, summary) =
            when (pending.toolName) {
                "write" -> "Save $path?" to args.text("content")
                "edit" -> "Change $path?" to "Replace “${args.text("old")}” with “${args.text("new")}”"
                IMAGE_TOOL -> "Make an image?" to args.text("prompt")
                else -> "Let it use ${pending.toolName}?" to pending.argumentsJson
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
            summary.take(SUMMARY_LIMIT),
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
    private inner class Applier(private val reply: LiveMessage) {
        private var thinkingStartedAtMs: Long? = null
        private var newTurn = false

        suspend fun apply(update: Update) {
            when (update) {
                is Update.Stream -> stream(update.event)
                is Update.Logged -> logged(update.event)
                is Update.Ask -> reply.approval.value = update.approval
                is Update.MakeImage -> update.result.complete(makeImage(reply, update.prompt))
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
                is ModelStreamEvent.Completed -> newTurn = true
            }
        }

        private fun logged(event: AgentEvent) {
            when (event) {
                is AgentEvent.ToolCallRequested ->
                    reply.steps.value += ReplyStep(stepTitle(event.toolName, event.argumentsJson), StepState.Running, event.callId)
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
                        reply.fail(ChatErrorKind.Refusal, Turns.refusalMessage(null, null), MessageStatus.Refused)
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
        val earlier: List<Past> = history.dropLast(1).map(::Past)
        val last: Past? = history.lastOrNull()?.takeIf { it.role == MessageRole.User }?.let(::Past)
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

        class Ask(val approval: ReplyApproval) : Update

        class MakeImage(val prompt: String, val result: CompletableDeferred<ToolExecutionResult>) : Update

        class Finished(val result: AgentRunResult) : Update
    }

    /** One raven's log and inbox, open while the app runs. */
    private class RavenLog(val events: FileAgentEventLog, val inbox: FileAgentInbox) : Closeable {
        override fun close() {
            events.close()
            inbox.close()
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

        private fun imageFailed(text: String) = ToolExecutionResult(text, isError = true, provenance = Provenance.Trusted)

        /** What a tool call did, for the person: "Saved memory/tea.md". */
        fun stepTitle(tool: String, argumentsJson: String): String {
            val args = jsonFields(argumentsJson)
            val title =
                when (tool) {
                    "read" -> "Read ${args.text("path")}"
                    "write" -> "Saved ${args.text("path")}"
                    "edit" -> "Edited ${args.text("path")}"
                    "glob" -> "Looked for ${args.text("pattern")}"
                    "grep" -> "Searched for “${args.text("pattern")}”"
                    IMAGE_TOOL -> "Made an image"
                    else -> "Used $tool"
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
