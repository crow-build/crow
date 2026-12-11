package crow.system

import crow.signals.Equality
import crow.signals.Lane
import crow.signals.Read
import crow.signals.externalSignal

/**
 * Deterministic [Dictation] for tests (`SYSTEM.md` "Testing").
 *
 * Installed by [ProcessHost.dictation][crow.system.dictation] on any non-Android `ProcessHost`, or
 * constructed directly. Defaults to [DictationAvailability.OnDevice] with the microphone allowed.
 * Each [start] opens a session that stays [DictationState.Listening] until the test speaks into it
 * with [partial], [level], [finish] or [fail]; [DictationSession.stop] moves it to
 * [DictationState.Finishing] and waits for [finish], as the real recognizer does. The same rules
 * apply as on the phone: one session at a time, a blank result is [DictationError.NoSpeech], and an
 * unavailable recognizer or a missing permission fails the session at once.
 */
public class FakeDictation : Dictation {
    private val availabilitySignal =
        externalSignal(
            initial = DictationAvailability.OnDevice,
            equality = Equality.Structural,
            lane = Lane.Immediate,
        )
    private val started = ArrayList<DictationRequest>()
    private var session: DictationSessionCore? = null
    private var permissionGranted = true

    override val availability: Read<DictationAvailability> = availabilitySignal

    /** Changes whether the phone can recognize on-device, as if a recognizer were (un)installed. */
    public fun setAvailability(availability: DictationAvailability) {
        availabilitySignal.value = availability
    }

    /** Grants or revokes `RECORD_AUDIO` for the next [start]. */
    public fun setPermissionGranted(granted: Boolean) {
        permissionGranted = granted
    }

    /** Every request started, in order (failed ones included). */
    public val requests: List<DictationRequest>
        get() = started.toList()

    /** The latest session, or `null` before the first [start]. */
    public val current: DictationSession?
        get() = session

    override fun start(request: DictationRequest): DictationSession {
        session?.cancel()
        started += request
        val next = DictationSessionCore()
        session = next
        when {
            availabilitySignal.peek() == DictationAvailability.Unavailable ->
                next.fail(DictationError.NotAvailable)
            !permissionGranted -> next.fail(DictationError.NoPermission)
        }
        return next
    }

    /** The current session hears [text] so far (ignored once it is over, or if [text] is blank). */
    public fun partial(text: String) {
        session?.partial(text)
    }

    /** The current session's voice level, 0..1 (only while listening). */
    public fun level(value: Float) {
        session?.level(value)
    }

    /**
     * Ends the current session with [text], or with what it heard so far when `null`: done, or
     * [DictationError.NoSpeech] when that is blank.
     */
    public fun finish(text: String? = null) {
        session?.finish(text)
    }

    /** Ends the current session with [error] ([DictationError.NoSpeech] after some text is done). */
    public fun fail(error: DictationError) {
        session?.fail(error)
    }
}
