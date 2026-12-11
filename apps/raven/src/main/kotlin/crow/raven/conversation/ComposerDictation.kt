package crow.raven.conversation

import crow.raven.backend.Transcriber
import crow.raven.backend.TranscriptionFailure
import crow.raven.backend.TranscriptionResult
import crow.raven.data.DictationEngine
import crow.runtime.TextState
import crow.signals.Disposable
import crow.signals.Read
import crow.signals.derived
import crow.signals.effect
import crow.signals.onCleanup
import crow.signals.runWithOwner
import crow.signals.signal
import crow.signals.untrack
import crow.system.Dictation
import crow.system.DictationError
import crow.system.DictationSession
import crow.system.DictationState
import crow.system.VoiceRecorder
import crow.system.VoiceRecording
import crow.system.VoiceRecordingState
import java.io.File

/** One short line above the composer when dictation can't go on, with what the person can do. */
internal enum class DictationProblem(val message: String, val action: DictationProblemAction?) {
    NoPermission("Raven needs the microphone to hear you.", DictationProblemAction.AllowMicrophone),
    NotOffline(
        "This phone can't recognize this language offline.",
        DictationProblemAction.UseWhisper,
    ),
    NoRecognizer("This phone can't recognize speech offline.", DictationProblemAction.UseWhisper),
    NoSpeech("Nothing was heard.", null),
    Busy("The microphone is busy. Try again.", null),
    NeedsFalKey("Whisper needs your fal key.", DictationProblemAction.AddFalKey),
    Network("Couldn't reach Whisper. Check the connection and try again.", null),
    Failed("Dictation stopped. Try again.", null),
}

/** The button on a [DictationProblem] line. */
internal enum class DictationProblemAction(val label: String) {
    AllowMicrophone("Allow"),
    UseWhisper("Use Whisper"),
    AddFalKey("Add key"),
}

/**
 * The composer's dictation: at most one session, its words written into [composer] at the caret.
 *
 * On this phone ([DictationEngine.OnDevice]) the words appear as they are spoken; with Whisper the
 * voice is recorded into [audioFile] and the text lands after [stop]. Either way the reply is never
 * sent: the person reads the text and sends it. Typing in the field, [cancel] (on send or leaving
 * the conversation) and the screen going away end the session and keep what is in the field.
 *
 * Create it inside the screen's `@Ui` body: it is bound to that owner and cancels on cleanup.
 *
 * @param post Runs a block on the main thread (the transcriber answers from a worker thread).
 */
internal class ComposerDictation(
    private val composer: TextState,
    private val dictation: Dictation,
    private val recorder: VoiceRecorder,
    private val transcriber: Transcriber,
    private val engine: Read<DictationEngine>,
    private val audioFile: File,
    private val post: (() -> Unit) -> Unit,
) {
    // Clicks call start() with no owner, so the session's effects are created under this one.
    private val owner =
        checkNotNull(crow.signals.currentOwner()) {
            "Create ComposerDictation inside a @Ui body or a root { }"
        }
    private val sessionSignal = signal<DictationSession?>(null)
    private val recordingSignal = signal<VoiceRecording?>(null)
    private val listeningSignal = signal(false)
    private val transcribingSignal = signal(false)
    private val problemSignal = signal<DictationProblem?>(null)

    /** The mic is open: the button shows stop. */
    val listening: Read<Boolean> = listeningSignal

    /** Whisper is turning the recording into text. */
    val transcribing: Read<Boolean> = transcribingSignal

    /** The voice's loudness, 0..1, for the button's pulse. */
    val level: Read<Float> = derived {
        sessionSignal.value?.level?.value ?: recordingSignal.value?.level?.value ?: 0f
    }

    /** What went wrong last, until the next start or [dismissProblem]. */
    val problem: Read<DictationProblem?> = problemSignal

    private var watches: List<Disposable> = emptyList()
    private var cancelTranscription: (() -> Unit)? = null
    private var anchor = 0
    private var prefix = ""
    private var suffix = ""
    private var inserted = ""
    private var writing = false

    // Only typing ends dictation: TextState also reports caret moves and no-op edits, and a caret
    // moved mid-sentence is put back after the words by the next partial result.
    private val removeListener = composer.addChangeListener { change ->
        if (
            change.textChanged && !writing && (listeningSignal.peek() || transcribingSignal.peek())
        ) {
            cancel()
        }
    }

    init {
        runWithOwner(owner) {
            onCleanup {
                cancel()
                removeListener()
            }
        }
    }

    /** Starts listening, or stops and keeps the words when already listening. */
    fun toggle() {
        if (listeningSignal.peek()) stop() else start()
    }

    /** Opens the mic with the chosen [engine]. Ignored while a session or transcription runs. */
    fun start() {
        if (listeningSignal.peek() || transcribingSignal.peek()) return
        problemSignal.value = null
        untrack {
            val text = composer.text
            anchor = composer.selection.max.coerceIn(0, text.length)
            prefix = if (anchor > 0 && !text[anchor - 1].isWhitespace()) " " else ""
            suffix = if (anchor < text.length && !text[anchor].isWhitespace()) " " else ""
        }
        inserted = ""
        listeningSignal.value = true
        when (engine.peek()) {
            DictationEngine.OnDevice -> listenOnDevice()
            DictationEngine.Whisper -> record()
        }
    }

    /**
     * Closes the mic and keeps the words: at once on this phone, after transcribing with Whisper.
     */
    fun stop() {
        sessionSignal.peek()?.stop()
        recordingSignal.peek()?.stop()
    }

    /** Ends dictation and drops what hasn't reached the field yet; the field keeps its text. */
    fun cancel() {
        cancelTranscription?.invoke()
        cancelTranscription = null
        sessionSignal.peek()?.cancel()
        recordingSignal.peek()?.cancel()
        finish()
    }

    /** Hides the [problem] line. */
    fun dismissProblem() {
        problemSignal.value = null
    }

    private fun listenOnDevice() {
        val session = dictation.start()
        sessionSignal.value = session
        watch {
            listOf(
                effect({ session.text.value }) { text, _ ->
                    if (sessionSignal.peek() === session && text.isNotEmpty()) write(text)
                },
                effect({ session.state.value }) { state, _ ->
                    when (state) {
                        is DictationState.Done -> {
                            write(state.text)
                            finish()
                        }
                        is DictationState.Failed -> fail(problemFor(state.error))
                        DictationState.Cancelled -> finish()
                        DictationState.Listening,
                        DictationState.Finishing -> Unit
                    }
                },
            )
        }
    }

    private fun record() {
        val recording = recorder.start(audioFile)
        recordingSignal.value = recording
        watch {
            listOf(
                effect({ recording.state.value }) { state, _ ->
                    when (state) {
                        is VoiceRecordingState.Done -> transcribe(state.file)
                        is VoiceRecordingState.Failed -> fail(problemFor(state.error))
                        VoiceRecordingState.Cancelled -> finish()
                        VoiceRecordingState.Recording -> Unit
                    }
                }
            )
        }
    }

    private fun transcribe(file: File) {
        disposeWatches()
        recordingSignal.value = null
        listeningSignal.value = false
        transcribingSignal.value = true
        var cancelled = false
        val cancelWork =
            transcriber.transcribe(file) { result ->
                post {
                    if (cancelled) return@post
                    cancelTranscription = null
                    when (result) {
                        is TranscriptionResult.Text -> {
                            write(result.text)
                            finish()
                        }
                        is TranscriptionResult.Failed -> fail(problemFor(result.failure))
                    }
                }
            }
        cancelTranscription = {
            cancelled = true
            cancelWork()
        }
    }

    /** Puts [text] where the dictation started, replacing what this session wrote before. */
    private fun write(text: String) {
        val words = text.trim()
        val next = if (words.isEmpty()) "" else prefix + words + suffix
        writing = true
        try {
            composer.edit {
                val end = (anchor + inserted.length).coerceAtMost(length)
                replace(anchor.coerceAtMost(length), end, next)
                select(anchor + next.length - suffix.length.coerceAtMost(next.length))
            }
        } finally {
            writing = false
        }
        inserted = next
    }

    private fun fail(problem: DictationProblem) {
        finish()
        problemSignal.value = problem
    }

    private fun finish() {
        disposeWatches()
        sessionSignal.value = null
        recordingSignal.value = null
        listeningSignal.value = false
        transcribingSignal.value = false
    }

    private fun watch(create: () -> List<Disposable>) {
        watches = runWithOwner(owner, create)
    }

    private fun disposeWatches() {
        val current = watches
        watches = emptyList()
        current.forEach { it.dispose() }
    }

    private companion object {
        fun problemFor(error: DictationError): DictationProblem =
            when (error) {
                DictationError.NoPermission -> DictationProblem.NoPermission
                DictationError.NotAvailable -> DictationProblem.NoRecognizer
                DictationError.LanguageNotAvailable -> DictationProblem.NotOffline
                DictationError.NoSpeech -> DictationProblem.NoSpeech
                DictationError.Busy -> DictationProblem.Busy
                DictationError.Other -> DictationProblem.Failed
            }

        fun problemFor(failure: TranscriptionFailure): DictationProblem =
            when (failure) {
                TranscriptionFailure.MissingKey,
                TranscriptionFailure.InvalidKey -> DictationProblem.NeedsFalKey
                TranscriptionFailure.Network -> DictationProblem.Network
                TranscriptionFailure.NoSpeech -> DictationProblem.NoSpeech
                TranscriptionFailure.Server -> DictationProblem.Failed
            }
    }
}
