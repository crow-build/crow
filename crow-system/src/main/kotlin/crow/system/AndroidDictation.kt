package crow.system

import android.Manifest
import android.annotation.TargetApi
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import crow.runtime.ProcessHost
import crow.signals.Equality
import crow.signals.Lane
import crow.signals.Read
import crow.signals.effect
import crow.signals.externalSignal
import crow.signals.runWithOwner

/**
 * The signals and rules every [DictationSession] shares, real or fake: partial text only while
 * listening, a blank final result is [DictationError.NoSpeech], a "nothing heard" error after some
 * text is a success, and nothing changes once the session is over. [onStop], [onCancel] and
 * [onEnded] tell the recognizer.
 */
internal class DictationSessionCore(
    private val onStop: () -> Unit = {},
    private val onCancel: () -> Unit = {},
    private val onEnded: () -> Unit = {},
) : DictationSession {
    private val textSignal = externalSignal("", lane = Lane.Immediate)
    private val levelSignal = externalSignal(0f, lane = Lane.Immediate)
    private val stateSignal =
        externalSignal<DictationState>(
            DictationState.Listening,
            equality = Equality.Structural,
            lane = Lane.Immediate,
        )

    override val text: Read<String> = textSignal
    override val level: Read<Float> = levelSignal
    override val state: Read<DictationState> = stateSignal

    val isOver: Boolean
        get() =
            when (stateSignal.peek()) {
                DictationState.Listening,
                DictationState.Finishing -> false
                else -> true
            }

    fun partial(text: String) {
        if (isOver || text.isBlank()) return
        textSignal.value = text
    }

    fun level(value: Float) {
        if (stateSignal.peek() != DictationState.Listening) return
        levelSignal.value = value.coerceIn(0f, 1f)
    }

    /** The recognizer's final result; `null` or blank keeps what was heard so far. */
    fun finish(final: String?) {
        if (isOver) return
        val text = final?.takeIf { it.isNotBlank() } ?: textSignal.peek()
        if (text.isBlank()) {
            end(DictationState.Failed(DictationError.NoSpeech))
        } else {
            textSignal.value = text
            end(DictationState.Done(text))
        }
    }

    fun fail(error: DictationError) {
        if (isOver) return
        // Silence after some speech is how a recognizer often ends: keep what it heard.
        val heard = textSignal.peek()
        if (error == DictationError.NoSpeech && heard.isNotBlank()) {
            end(DictationState.Done(heard))
        } else {
            end(DictationState.Failed(error))
        }
    }

    override fun stop() {
        if (stateSignal.peek() != DictationState.Listening) return
        levelSignal.value = 0f
        stateSignal.value = DictationState.Finishing
        onStop()
    }

    override fun cancel() {
        if (isOver) return
        textSignal.value = ""
        onCancel() // before end(), whose onEnded releases the recognizer
        end(DictationState.Cancelled)
    }

    private fun end(state: DictationState) {
        levelSignal.value = 0f
        stateSignal.value = state
        onEnded()
    }
}

/** What [AndroidDictation] needs from `SpeechRecognizer`: a seam so tests can drive the callbacks. */
internal interface SpeechEngine {
    fun startListening(intent: Intent, listener: RecognitionListener)

    fun stopListening()

    fun cancel()

    fun destroy()
}

@TargetApi(31)
private class OnDeviceSpeechEngine(context: Context) : SpeechEngine {
    private val recognizer = SpeechRecognizer.createOnDeviceSpeechRecognizer(context)

    override fun startListening(intent: Intent, listener: RecognitionListener) {
        recognizer.setRecognitionListener(listener)
        recognizer.startListening(intent)
    }

    override fun stopListening() = recognizer.stopListening()

    override fun cancel() = recognizer.cancel()

    override fun destroy() = recognizer.destroy()
}

/**
 * [Dictation] on Android's on-device `SpeechRecognizer` (API 31+), never the network one.
 *
 * @param onDeviceAvailable whether an on-device recognizer is installed (a seam for tests).
 * @param hasMicrophonePermission whether `RECORD_AUDIO` is granted (a seam for tests).
 * @param newEngine opens a recognizer for one session (a seam for tests).
 */
internal class AndroidDictation(
    private val process: ProcessHost,
    private val context: Context,
    private val onDeviceAvailable: (Context) -> Boolean = ::onDeviceRecognizerInstalled,
    private val hasMicrophonePermission: (Context) -> Boolean = {
        it.checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
    },
    private val newEngine: (Context) -> SpeechEngine = { OnDeviceSpeechEngine(it) },
) : Dictation {
    private val availabilitySignal =
        externalSignal(
            initial = queryAvailability(),
            equality = Equality.Structural,
            lane = Lane.Immediate,
        )

    override val availability: Read<DictationAvailability> = availabilitySignal

    private var current: DictationSessionCore? = null

    init {
        if (!process.owner.isDisposed) {
            var lastForeground = process.isForeground.peek()
            runWithOwner(process.owner) {
                effect({ process.isForeground.value }) { fg, _ ->
                    val was = lastForeground
                    lastForeground = fg
                    // The person may have installed a language pack or a recognizer meanwhile.
                    if (fg && !was) refresh()
                }
            }
        }
    }

    private fun queryAvailability(): DictationAvailability =
        if (onDeviceAvailable(context)) DictationAvailability.OnDevice
        else DictationAvailability.Unavailable

    private fun refresh(): DictationAvailability {
        val now = queryAvailability()
        if (availabilitySignal.peek() != now) availabilitySignal.value = now
        return now
    }

    override fun start(request: DictationRequest): DictationSession {
        current?.cancel()
        if (refresh() == DictationAvailability.Unavailable) {
            return failed(DictationError.NotAvailable)
        }
        if (!hasMicrophonePermission(context)) return failed(DictationError.NoPermission)
        val engine =
            try {
                newEngine(context)
            } catch (err: Exception) {
                SystemLog.warn(TAG, "Couldn't open the on-device recognizer", err)
                return failed(DictationError.Other)
            }
        // A session ends once, so the recognizer is released once.
        val session =
            DictationSessionCore(
                onStop = { engine.stopListening() },
                onCancel = { engine.cancel() },
                onEnded = { engine.destroy() },
            )
        current = session
        try {
            engine.startListening(recognizeIntent(request), Listener(session))
        } catch (err: Exception) {
            SystemLog.warn(TAG, "Couldn't start listening", err)
            session.fail(DictationError.Other)
        }
        return session
    }

    private fun failed(error: DictationError): DictationSession =
        DictationSessionCore().also { it.fail(error) }

    private class Listener(private val session: DictationSessionCore) : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {}

        override fun onBeginningOfSpeech() {}

        override fun onRmsChanged(rmsdB: Float) = session.level(levelOf(rmsdB))

        override fun onBufferReceived(buffer: ByteArray?) {}

        override fun onEndOfSpeech() {}

        override fun onError(error: Int) = session.fail(errorOf(error))

        override fun onResults(results: Bundle?) = session.finish(firstResult(results))

        override fun onPartialResults(partialResults: Bundle?) {
            firstResult(partialResults)?.let(session::partial)
        }

        override fun onEvent(eventType: Int, params: Bundle?) {}
    }

    internal companion object {
        private const val TAG = "CrowDictation"

        private fun onDeviceRecognizerInstalled(context: Context): Boolean =
            Build.VERSION.SDK_INT >= 31 && SpeechRecognizer.isOnDeviceRecognitionAvailable(context)

        /** Free-form speech with partial results, kept on the phone. */
        fun recognizeIntent(request: DictationRequest): Intent =
            Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(
                    RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                    RecognizerIntent.LANGUAGE_MODEL_FREE_FORM,
                )
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                request.languageTag?.let { putExtra(RecognizerIntent.EXTRA_LANGUAGE, it) }
            }

        /** The recognizer's RMS dB (about -2 in silence to 10 when loud) as 0..1. */
        fun levelOf(rmsdB: Float): Float = ((rmsdB + 2f) / 12f).coerceIn(0f, 1f)

        fun errorOf(code: Int): DictationError =
            when (code) {
                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> DictationError.NoPermission
                SpeechRecognizer.ERROR_SPEECH_TIMEOUT,
                SpeechRecognizer.ERROR_NO_MATCH -> DictationError.NoSpeech
                SpeechRecognizer.ERROR_RECOGNIZER_BUSY,
                SpeechRecognizer.ERROR_TOO_MANY_REQUESTS -> DictationError.Busy
                SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED,
                SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> DictationError.LanguageNotAvailable
                else -> DictationError.Other
            }

        private fun firstResult(bundle: Bundle?): String? =
            bundle
                ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                ?.firstOrNull { it.isNotBlank() }
    }
}
