package crow.raven.conversation

import crow.raven.backend.ChatBackend
import crow.raven.backend.ChatBackends
import crow.raven.backend.ChatRequest
import crow.raven.backend.ChatStreamEvent
import crow.raven.backend.ImageBackend
import crow.raven.backend.ImageEvent
import crow.raven.backend.ImageRequest
import crow.raven.data.BackendMode
import crow.raven.data.ChatErrorKind
import crow.raven.data.ChatKeys
import crow.raven.data.ChatSettings
import crow.raven.data.ImageStore
import crow.raven.data.MediaItem
import crow.raven.data.MessageStatus
import crow.signals.Read
import crow.signals.signal
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.launch

/**
 * What a reply is sent with besides the conversation: the [system] message (a raven's identity,
 * soul, rules and memory) and at most [maxTurns] of the latest turns.
 */
public data class ReplyContext(
    val system: String? = null,
    val maxTurns: Int = Int.MAX_VALUE,
) {
    init {
        require(maxTurns > 0) { "A reply needs at least one turn" }
    }
}

/**
 * Runs one reply at a time: streams it from the chosen backend and, when the model asks for an
 * image (its `generate_image` tool), makes the image. Events arrive on backend threads and are
 * applied on the graph thread; stopping cancels the job, so nothing from a stopped turn lands.
 *
 * Replaced by `crow-agent` in Raven R2.
 */
public class TurnRunner(
    private val settings: ChatSettings,
    private val keys: ChatKeys,
    private val backends: ChatBackends,
    /** Where images are kept; `null` means the model is never offered images. */
    public val images: ImageStore?,
    private val scope: CoroutineScope,
    private val clock: () -> Long = System::currentTimeMillis,
    private val ids: () -> String = { java.util.UUID.randomUUID().toString() },
) : AutoCloseable {
    private val running = signal(false)
    private var job: Job? = null
    private var reply: LiveMessage? = null
    private var persist: ((LiveMessage) -> Unit)? = null

    /** `true` while a reply streams or its image is being made. */
    public val isRunning: Read<Boolean>
        get() = running

    /**
     * Streams [reply] (status `Streaming`) as the answer to [history], calling [persist] with it
     * once it settles: completed, refused, failed or stopped. A running turn is stopped first.
     * [context] adds the system message and caps how much history is sent.
     */
    public fun start(
        reply: LiveMessage,
        history: List<LiveMessage>,
        context: ReplyContext = ReplyContext(),
        persist: (LiveMessage) -> Unit,
    ) {
        stop()
        this.reply = reply
        this.persist = persist
        running.value = true
        // Lazy, so `job` names this turn before its body can run (whatever the dispatcher).
        val started =
            scope.launch(start = CoroutineStart.LAZY) {
                try {
                    run(reply, history, context)
                } finally {
                    // stop() settles a stopped turn itself (and clears `job`), so it never settles
                    // twice;
                    // an unexpected failure still settles, so the app can't stay stuck "streaming".
                    if (job === coroutineContext[Job]) settle()
                }
            }
        job = started
        started.start()
    }

    /** Stops a running turn when the graph closes, saving it before the store closes. */
    override fun close() {
        stop()
    }

    /** Stops the running turn now: what streamed so far is kept and saved as `Stopped`. */
    public fun stop() {
        val current = reply ?: return
        job?.cancel()
        if (current.status.peek() == MessageStatus.Streaming)
            current.status.value = MessageStatus.Stopped
        settle()
    }

    private fun settle() {
        val settled = reply ?: return
        val save = persist
        job = null
        reply = null
        persist = null
        running.value = false
        save?.invoke(settled)
    }

    private suspend fun run(
        reply: LiveMessage,
        history: List<LiveMessage>,
        context: ReplyContext,
    ) {
        val mode = settings.backend.peek()
        val key = keys.openRouter.getKey()
        if (mode == BackendMode.OpenRouter && key.isBlank()) {
            reply.fail(
                ChatErrorKind.MissingKey,
                "Add your OpenRouter API key in Settings, or switch to FakeBackend for offline testing.",
            )
            return
        }
        val turns = Turns.requestTurns(history, context.maxTurns)
        if (turns.isEmpty()) {
            reply.fail(ChatErrorKind.InvalidRequest, "Nothing to send yet.")
            return
        }
        val request =
            ChatRequest(
                apiKey = key,
                modelId = settings.modelId.peek(),
                effort = settings.effort.peek(),
                messages = turns,
                imageTool = images != null,
                system = context.system,
            )
        val backend = if (mode == BackendMode.Fake) backends.fakeChat else backends.chat
        var imagePrompt: String? = null
        var thinkingStartedAtMs: Long? = null
        fun finishThinkingDuration() {
            val started = thinkingStartedAtMs ?: return
            if (reply.thinkingDurationSeconds.peek() == null) {
                reply.thinkingDurationSeconds.value =
                    ((clock() - started) / 1000L).toInt().coerceAtLeast(0)
            }
        }
        try {
            backend.events(request).collect { event ->
                when (event) {
                    is ChatStreamEvent.ThinkingDelta -> {
                        if (event.delta.isNotEmpty()) {
                            if (thinkingStartedAtMs == null) thinkingStartedAtMs = clock()
                            reply.thinking.value += event.delta
                        }
                    }
                    is ChatStreamEvent.TextDelta -> {
                        if (event.delta.isNotEmpty()) {
                            finishThinkingDuration()
                            reply.text.value += event.delta
                        }
                    }
                    is ChatStreamEvent.ImageRequested -> {
                        finishThinkingDuration()
                        imagePrompt = event.prompt
                    }
                    is ChatStreamEvent.Completed -> {
                        finishThinkingDuration()
                        reply.errorMessage.value = null
                        reply.errorKind.value = null
                        // A reply that goes on to draw stays Streaming until the image is made, so
                        // a Stop in between saves it as Stopped (retryable), never as an empty
                        // Complete.
                        if (imagePrompt == null) reply.status.value = MessageStatus.Complete
                    }
                    is ChatStreamEvent.Refused -> {
                        finishThinkingDuration()
                        // A refusal can land mid-reply; the partial text before it is not an
                        // answer.
                        reply.text.value = ""
                        reply.fail(
                            ChatErrorKind.Refusal,
                            Turns.refusalMessage(event.category, event.explanation),
                            MessageStatus.Refused,
                        )
                    }
                    is ChatStreamEvent.Failed -> {
                        finishThinkingDuration()
                        reply.fail(event.error.kind, event.error.message)
                    }
                }
            }
        } finally {
            // Preserve measured thinking duration even when cancelled mid-thought by stop().
            finishThinkingDuration()
        }
        val prompt = imagePrompt
        if (prompt != null && reply.status.peek() == MessageStatus.Streaming) {
            reply.imagePrompt.value = prompt
            makeImage(reply, prompt, mode)
        }
    }

    /** Makes the image for [reply]: fal with the user's key, or offline in Fake mode. */
    private suspend fun makeImage(reply: LiveMessage, prompt: String, mode: BackendMode) {
        val images = images
        val key = keys.fal.getKey()
        if (images == null || (mode == BackendMode.OpenRouter && key.isBlank())) {
            reply.fail(ChatErrorKind.MissingKey, "Add your fal key in Settings to create images.")
            return
        }
        val backend = if (mode == BackendMode.Fake) backends.fakeImage else backends.image
        val request =
            ImageRequest(
                key,
                settings.imageModel.peek().id,
                prompt,
                File(images.dir, "${reply.id}.png"),
            )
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
                            prompt = request.prompt,
                            model = request.model,
                            width = event.width,
                            height = event.height,
                            path = event.file.absolutePath,
                            createdAtMs = clock(),
                        )
                    images.media.add(item)
                    reply.imageQueuePosition.value = null
                    reply.image.value = item
                    reply.status.value = MessageStatus.Complete
                }
                is ImageEvent.Refused ->
                    reply.fail(ChatErrorKind.Refusal, event.message, MessageStatus.Refused)
                is ImageEvent.Failed -> reply.fail(event.error.kind, event.error.message)
            }
        }
    }
}

/**
 * The backend's callback stream as a [Flow]: events are buffered without limit (tokens arrive
 * faster than frames) and the flow ends after the terminal event. Only a flow cancelled before its
 * terminal event cancels the request: `awaitClose` also runs on a normal end, and cancelling a
 * finished fal job would send it a needless cancel request.
 */
internal fun ChatBackend.events(request: ChatRequest): Flow<ChatStreamEvent> = callbackFlow {
    val finished = AtomicBoolean(false)
    val handle =
        stream(request) { event ->
            trySend(event)
            if (
                event is ChatStreamEvent.Completed ||
                    event is ChatStreamEvent.Refused ||
                    event is ChatStreamEvent.Failed
            ) {
                finished.set(true)
                channel.close()
            }
        }
    awaitClose { if (!finished.get()) handle.cancel() }
}
    .buffer(Channel.UNLIMITED)

internal fun ImageBackend.events(request: ImageRequest): Flow<ImageEvent> = callbackFlow {
    val finished = AtomicBoolean(false)
    val handle =
        generate(request) { event ->
            trySend(event)
            if (
                event is ImageEvent.Completed ||
                    event is ImageEvent.Refused ||
                    event is ImageEvent.Failed
            ) {
                finished.set(true)
                channel.close()
            }
        }
    awaitClose { if (!finished.get()) handle.cancel() }
}
    .buffer(Channel.UNLIMITED)
