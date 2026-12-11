package crow.system

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.Looper
import crow.runtime.ProcessHost
import crow.runtime.ProcessKey
import crow.signals.Equality
import crow.signals.Lane
import crow.signals.Read
import crow.signals.externalSignal
import crow.ui.node.androidContext
import java.io.File
import kotlin.math.sqrt

/** Where a [VoiceRecording] is. */
public sealed interface VoiceRecordingState {
    /** The microphone is open and writing to the file. */
    public data object Recording : VoiceRecordingState

    /** Stopped; [file] holds [durationMillis] of AAC audio in MP4 (`.m4a`). */
    public data class Done(val file: File, val durationMillis: Long) : VoiceRecordingState

    /** Ended without a usable file (the file is deleted). */
    public data class Failed(val error: DictationError) : VoiceRecordingState

    /** [VoiceRecording.cancel] was called; the file is deleted. */
    public data object Cancelled : VoiceRecordingState
}

/** One recording, from [VoiceRecorder.start] until it is done, failed or cancelled. */
public interface VoiceRecording {
    /** The voice's loudness from 0 (silence) to 1, for a pulse. */
    public val level: Read<Float>

    /** Where the recording is; it ends in [VoiceRecordingState.Done], `Failed` or `Cancelled`. */
    public val state: Read<VoiceRecordingState>

    /** Stops and keeps the file ([VoiceRecordingState.Done]). */
    public fun stop()

    /** Stops and deletes the file ([VoiceRecordingState.Cancelled]). */
    public fun cancel()
}

/**
 * Records the voice to a file, for an app that transcribes it elsewhere (a speech-to-text service
 * the person chose). For speech-to-text on the phone itself, use [Dictation].
 *
 * The audio is AAC in MP4 (`.m4a`), mono, 16 kHz: small, and what speech services accept. The caller
 * owns the file: it passes the path, and deletes the file once it is done with it. Like [Dictation],
 * the app declares `RECORD_AUDIO` and the screen asks for it; without it a recording fails with
 * [DictationError.NoPermission].
 */
public interface VoiceRecorder {
    /**
     * Opens the microphone and starts writing to [file] (replaced if it exists). Call on the main
     * thread (from a tap). A recording still running is cancelled first: one at a time.
     */
    public fun start(file: File): VoiceRecording
}

/**
 * [ProcessKey] attaching one [VoiceRecorder] per [ProcessHost]. Tests can pre-install a
 * [FakeVoiceRecorder] under it.
 */
public val VoiceRecorderProcessKey: ProcessKey<VoiceRecorder> =
    ProcessKey("crow.system.voiceRecorder")

/**
 * Process-scoped [VoiceRecorder] attached lazily via [VoiceRecorderProcessKey]: `MediaRecorder` on
 * an Android `CrowApplication`, a [FakeVoiceRecorder] on a non-Android host such as
 * `TestProcessHost`.
 */
public val ProcessHost.voiceRecorder: VoiceRecorder
    get() =
        getOrPut(VoiceRecorderProcessKey) {
            val ctx = runCatching { androidContext }.getOrNull()
            if (ctx != null) AndroidVoiceRecorder(ctx) else FakeVoiceRecorder()
        }

/**
 * The signals and rules every [VoiceRecording] shares: once over, nothing changes, and a cancelled
 * or failed recording leaves no file behind.
 */
internal class VoiceRecordingCore(
    private val file: File,
    private val release: () -> Long = { 0L },
) : VoiceRecording {
    private val levelSignal = externalSignal(0f, lane = Lane.Immediate)
    private val stateSignal =
        externalSignal<VoiceRecordingState>(
            VoiceRecordingState.Recording,
            equality = Equality.Structural,
            lane = Lane.Immediate,
        )

    override val level: Read<Float> = levelSignal
    override val state: Read<VoiceRecordingState> = stateSignal

    val isOver: Boolean
        get() = stateSignal.peek() != VoiceRecordingState.Recording

    fun level(value: Float) {
        if (isOver) return
        levelSignal.value = value.coerceIn(0f, 1f)
    }

    override fun stop() {
        if (isOver) return
        val duration =
            try {
                release()
            } catch (err: Exception) {
                // MediaRecorder.stop() throws when nothing was recorded (stopped right away).
                SystemLog.warn(TAG, "Couldn't finish the recording", err)
                -1L
            }
        if (duration < 0L || !file.exists() || file.length() == 0L) {
            end(VoiceRecordingState.Failed(DictationError.NoSpeech))
        } else {
            end(VoiceRecordingState.Done(file, duration))
        }
    }

    override fun cancel() {
        if (isOver) return
        runCatching { release() }
        end(VoiceRecordingState.Cancelled)
    }

    fun fail(error: DictationError) {
        if (isOver) return
        runCatching { release() }
        end(VoiceRecordingState.Failed(error))
    }

    private fun end(state: VoiceRecordingState) {
        if (state !is VoiceRecordingState.Done) file.delete()
        levelSignal.value = 0f
        stateSignal.value = state
    }

    private companion object {
        const val TAG = "CrowVoiceRecorder"
    }
}

/** [VoiceRecorder] on `MediaRecorder`, its level polled from `maxAmplitude` every frame or so. */
internal class AndroidVoiceRecorder(
    private val context: Context,
    private val hasMicrophonePermission: (Context) -> Boolean = {
        it.checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
    },
) : VoiceRecorder {
    private val main = Handler(Looper.getMainLooper())
    private var current: VoiceRecordingCore? = null

    override fun start(file: File): VoiceRecording {
        current?.cancel()
        file.delete()
        if (!hasMicrophonePermission(context)) {
            return VoiceRecordingCore(file).also { it.fail(DictationError.NoPermission) }
        }
        @Suppress("DEPRECATION") // the Context constructor is API 31+
        val recorder =
            if (Build.VERSION.SDK_INT >= 31) MediaRecorder(context) else MediaRecorder()
        val startedAt = System.nanoTime()
        var released = false
        lateinit var poll: Runnable
        val recording =
            VoiceRecordingCore(file) {
                if (released) return@VoiceRecordingCore 0L
                released = true
                main.removeCallbacks(poll)
                try {
                    recorder.stop()
                    (System.nanoTime() - startedAt) / 1_000_000L
                } finally {
                    recorder.release()
                }
            }
        poll = Runnable {
            if (recording.isOver) return@Runnable
            // maxAmplitude is the peak since the last call, 0..32767; sqrt lifts quiet speech.
            recording.level(sqrt(recorder.maxAmplitude / 32767f))
            main.postDelayed(poll, LEVEL_POLL_MILLIS)
        }
        current = recording
        try {
            recorder.setAudioSource(MediaRecorder.AudioSource.VOICE_RECOGNITION)
            recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            recorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            recorder.setAudioChannels(1)
            recorder.setAudioSamplingRate(16_000)
            recorder.setAudioEncodingBitRate(32_000)
            recorder.setOutputFile(file.absolutePath)
            recorder.prepare()
            recorder.start()
        } catch (err: Exception) {
            SystemLog.warn(TAG, "Couldn't start recording", err)
            released = true
            recorder.release()
            recording.fail(DictationError.Other)
            return recording
        }
        main.postDelayed(poll, LEVEL_POLL_MILLIS)
        return recording
    }

    private companion object {
        const val TAG = "CrowVoiceRecorder"
        const val LEVEL_POLL_MILLIS = 50L
    }
}
