package crow.system

import java.io.File

/**
 * Deterministic [VoiceRecorder] for tests (`SYSTEM.md` "Testing").
 *
 * Installed by [ProcessHost.voiceRecorder][crow.system.voiceRecorder] on any non-Android
 * `ProcessHost`, or constructed directly. A recording stays [VoiceRecordingState.Recording] until
 * stopped; [VoiceRecording.stop] writes [audio] to the file and ends
 * [VoiceRecordingState.Done] with [durationMillis], so code under test gets a real file to upload
 * and delete. Same rules as on the phone: one recording at a time, and a cancelled or failed
 * recording leaves no file.
 *
 * @param audio The bytes a stopped recording writes; empty means nothing was heard
 *   ([DictationError.NoSpeech]).
 * @param durationMillis The duration a stopped recording reports.
 */
public class FakeVoiceRecorder(
    private val audio: ByteArray = byteArrayOf(0, 0, 0, 24),
    private val durationMillis: Long = 1_000L,
) : VoiceRecorder {
    private val started = ArrayList<File>()
    private var recording: VoiceRecordingCore? = null
    private var permissionGranted = true

    /** Grants or revokes `RECORD_AUDIO` for the next [start]. */
    public fun setPermissionGranted(granted: Boolean) {
        permissionGranted = granted
    }

    /** Every file a recording was started into, in order. */
    public val files: List<File>
        get() = started.toList()

    /** The latest recording, or `null` before the first [start]. */
    public val current: VoiceRecording?
        get() = recording

    override fun start(file: File): VoiceRecording {
        recording?.cancel()
        file.delete()
        started += file
        val next =
            VoiceRecordingCore(file) {
                if (audio.isEmpty()) -1L
                else {
                    file.writeBytes(audio)
                    durationMillis
                }
            }
        recording = next
        if (!permissionGranted) next.fail(DictationError.NoPermission)
        return next
    }

    /** The current recording's voice level, 0..1. */
    public fun level(value: Float) {
        recording?.level(value)
    }

    /** Ends the current recording with [error], deleting its file. */
    public fun fail(error: DictationError) {
        recording?.fail(error)
    }
}
