package crow.raven.backend

import java.io.File

/** Why a [Transcriber] returned no text. */
internal enum class TranscriptionFailure {
    /** No fal key is saved. */
    MissingKey,

    /** fal refused the key (401 or 403). */
    InvalidKey,

    /** fal couldn't be reached. */
    Network,

    /** The recording held no words. */
    NoSpeech,

    /** fal failed some other way. */
    Server,
}

/** Outcome of one [Transcriber.transcribe]. */
internal sealed interface TranscriptionResult {
    /** The words spoken, trimmed and not blank. */
    data class Text(val text: String) : TranscriptionResult

    /** No text, and why. */
    data class Failed(val failure: TranscriptionFailure, val message: String) : TranscriptionResult
}

/**
 * Turns a voice recording into text with a service the person chose (Whisper on fal).
 *
 * [transcribe] works off the main thread and calls `onResult` once, on any thread. It deletes the
 * recording in every outcome (text, failure, cancel): a recording is never kept. The function it
 * returns cancels the work; after it, `onResult` is never called.
 */
internal fun interface Transcriber {
    fun transcribe(file: File, onResult: (TranscriptionResult) -> Unit): () -> Unit
}
