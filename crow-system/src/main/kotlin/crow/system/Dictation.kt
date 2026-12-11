package crow.system

import crow.runtime.ProcessHost
import crow.runtime.ProcessKey
import crow.signals.Read
import crow.ui.node.androidContext

/** Whether this phone can turn speech into text without sending audio anywhere ([Dictation]). */
public enum class DictationAvailability {
    /** An on-device recognizer is installed (API 31+). */
    OnDevice,

    /** No on-device recognizer: below API 31, or the phone ships none. */
    Unavailable,
}

/** What one [Dictation.start] listens for. */
public data class DictationRequest(
    /**
     * BCP 47 tag of the language spoken, for example `"en-US"` or `"fa-IR"`; `null` for the
     * phone's own language.
     */
    val languageTag: String? = null,
)

/** Why a [DictationSession] ended without text ([DictationState.Failed]). */
public enum class DictationError {
    /** The app doesn't hold `RECORD_AUDIO`; ask with the screen's permission prompt. */
    NoPermission,

    /** This phone has no on-device recognizer ([DictationAvailability.Unavailable]). */
    NotAvailable,

    /** The recognizer can't do the requested language on-device (not supported or not installed). */
    LanguageNotAvailable,

    /** Nothing was heard, or nothing that could be recognized. */
    NoSpeech,

    /** Another app or session is using the recognizer. */
    Busy,

    /** The microphone or the recognizer failed. */
    Other,
}

/** Where a [DictationSession] is. */
public sealed interface DictationState {
    /** The microphone is open; [DictationSession.text] follows the speech. */
    public data object Listening : DictationState

    /** [DictationSession.stop] was called; the final text is on its way. */
    public data object Finishing : DictationState

    /** Finished with [text] (also in [DictationSession.text]). */
    public data class Done(val text: String) : DictationState

    /** Ended without text. */
    public data class Failed(val error: DictationError) : DictationState

    /** [DictationSession.cancel] was called; nothing is delivered. */
    public data object Cancelled : DictationState
}

/**
 * One stretch of listening, from [Dictation.start] until it is done, failed or cancelled. Its
 * signals change on the main thread.
 */
public interface DictationSession {
    /** What has been recognized so far: partial results while listening, then the final text. */
    public val text: Read<String>

    /** The voice's loudness from 0 (silence) to 1, for a pulse or a level meter. */
    public val level: Read<Float>

    /** Where the session is; it ends in [DictationState.Done], `Failed` or `Cancelled`. */
    public val state: Read<DictationState>

    /** Stops listening and delivers the final text ([DictationState.Done]). */
    public fun stop()

    /** Stops listening and drops everything ([DictationState.Cancelled]). */
    public fun cancel()
}

/**
 * Speech-to-text on the phone itself, for a dictation button in a text field.
 *
 * Only an on-device recognizer is used (`SpeechRecognizer.createOnDeviceSpeechRecognizer`, API
 * 31+): audio never leaves the phone, and there is no silent fallback to a network recognizer, which
 * would send the person's voice to a third party they didn't choose. Where the phone can't (no
 * recognizer, or not the language), the session fails with [DictationError.NotAvailable] or
 * [DictationError.LanguageNotAvailable] and the app can offer another way it lets the person choose.
 *
 * The app declares `RECORD_AUDIO` in its own manifest (`crow-system` doesn't, so apps that never
 * dictate don't ask for the microphone), and the screen asks for it (`rememberPermissionState`),
 * because Android shows that dialog over an activity; without it a session fails with
 * [DictationError.NoPermission].
 */
public interface Dictation {
    /** Whether this phone has an on-device recognizer; refreshed when the app returns to the foreground. */
    public val availability: Read<DictationAvailability>

    /**
     * Opens the microphone and starts listening. Call on the main thread (from a tap). A session
     * that is still listening is cancelled first: one at a time.
     */
    public fun start(request: DictationRequest = DictationRequest()): DictationSession
}

/**
 * [ProcessKey] attaching one [Dictation] per [ProcessHost]. Tests can pre-install a
 * [FakeDictation] under it.
 */
public val DictationProcessKey: ProcessKey<Dictation> = ProcessKey("crow.system.dictation")

/**
 * Process-scoped [Dictation] attached lazily via [DictationProcessKey]: the on-device recognizer on
 * an Android `CrowApplication`, a [FakeDictation] on a non-Android host such as `TestProcessHost`.
 */
public val ProcessHost.dictation: Dictation
    get() =
        getOrPut(DictationProcessKey) {
            val ctx = runCatching { androidContext }.getOrNull()
            if (ctx != null) AndroidDictation(this, ctx) else FakeDictation()
        }
