package crow.system

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import crow.runtime.TestProcessHost
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * [Dictation]: the rules every session follows ([FakeDictation] and [AndroidDictation] share them),
 * and how [AndroidDictation] drives the on-device recognizer through its [SpeechEngine] seam.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DictationTest {

    @get:Rule val tmp = TemporaryFolder()

    private val context: Context
        get() = RuntimeEnvironment.getApplication()

    /** A recognizer the test speaks through: it records what the session asked of it. */
    private class ScriptedEngine : SpeechEngine {
        var intent: Intent? = null
        var listener: RecognitionListener? = null
        val calls = ArrayList<String>()

        override fun startListening(intent: Intent, listener: RecognitionListener) {
            this.intent = intent
            this.listener = listener
            calls += "start"
        }

        override fun stopListening() {
            calls += "stop"
        }

        override fun cancel() {
            calls += "cancel"
        }

        override fun destroy() {
            calls += "destroy"
        }

        fun partial(text: String) = listener!!.onPartialResults(bundleOf(text))

        fun results(vararg texts: String) = listener!!.onResults(bundleOf(*texts))

        private fun bundleOf(vararg texts: String): Bundle =
            Bundle().apply {
                putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION, ArrayList(texts.toList()))
            }
    }

    /** What the phone reports; tests flip these as the person would in Settings. */
    private class Phone(var available: Boolean, var permitted: Boolean)

    private class Setup(
        val process: TestProcessHost,
        val dictation: AndroidDictation,
        val engines: MutableList<ScriptedEngine>,
        val phone: Phone,
    )

    private fun setup(
        available: Boolean = true,
        permitted: Boolean = true,
        failToOpen: Boolean = false,
    ): Setup {
        val process = TestProcessHost().apply { setForeground(true) }
        val engines = ArrayList<ScriptedEngine>()
        val phone = Phone(available, permitted)
        val dictation =
            AndroidDictation(
                process,
                context,
                onDeviceAvailable = { phone.available },
                hasMicrophonePermission = { phone.permitted },
                newEngine = {
                    if (failToOpen) error("no recognizer service")
                    ScriptedEngine().also { engines += it }
                },
            )
        return Setup(process, dictation, engines, phone)
    }

    // --- The fake ------------------------------------------------------------------------------

    @Test
    fun theFakeListensUntilTheTestFinishesAndKeepsTheRules() {
        val fake = FakeDictation()
        val session = fake.start(DictationRequest("en-US"))
        assertEquals(DictationState.Listening, session.state.peek())
        fake.partial("hello")
        fake.level(0.5f)
        assertEquals("hello", session.text.peek())
        assertEquals(0.5f, session.level.peek())
        fake.level(3f)
        assertEquals(1f, session.level.peek(), "clamped to 0..1")
        session.stop()
        assertEquals(DictationState.Finishing, session.state.peek())
        assertEquals(0f, session.level.peek(), "no level once the microphone is closing")
        fake.level(0.7f)
        assertEquals(0f, session.level.peek())
        fake.finish("hello world")
        assertEquals(DictationState.Done("hello world"), session.state.peek())
        assertEquals("hello world", session.text.peek())
        fake.partial("late")
        fake.fail(DictationError.Other)
        assertEquals(DictationState.Done("hello world"), session.state.peek(), "over is over")
        assertEquals("hello world", session.text.peek())
        assertEquals(listOf(DictationRequest("en-US")), fake.requests)
    }

    @Test
    fun aBlankResultIsNoSpeechButSilenceAfterSomeTextIsDone() {
        val fake = FakeDictation()
        val silent = fake.start()
        fake.finish()
        assertEquals(DictationState.Failed(DictationError.NoSpeech), silent.state.peek())

        val spoke = fake.start()
        fake.partial("buy milk")
        fake.fail(DictationError.NoSpeech)
        assertEquals(DictationState.Done("buy milk"), spoke.state.peek())

        val broken = fake.start()
        fake.partial("buy")
        fake.fail(DictationError.Other)
        assertEquals(DictationState.Failed(DictationError.Other), broken.state.peek())
    }

    @Test
    fun theFakeFailsAtOnceWithoutARecognizerOrThePermission() {
        val fake = FakeDictation()
        fake.setAvailability(DictationAvailability.Unavailable)
        assertEquals(
            DictationState.Failed(DictationError.NotAvailable),
            fake.start().state.peek(),
        )
        fake.setAvailability(DictationAvailability.OnDevice)
        fake.setPermissionGranted(false)
        assertEquals(
            DictationState.Failed(DictationError.NoPermission),
            fake.start().state.peek(),
        )
    }

    @Test
    fun startingAgainCancelsTheSessionStillListening() {
        val fake = FakeDictation()
        val first = fake.start()
        fake.partial("first")
        val second = fake.start()
        assertEquals(DictationState.Cancelled, first.state.peek())
        assertEquals("", first.text.peek(), "a cancelled session delivers nothing")
        assertSame(second, fake.current)
        assertEquals(DictationState.Listening, second.state.peek())
    }

    @Test
    fun aProcessWithoutAndroidGetsTheFake() {
        assertIs<FakeDictation>(TestProcessHost().dictation)
    }

    // --- The on-device recognizer --------------------------------------------------------------

    @Test
    fun itAsksForFreeFormSpeechWithPartialResultsKeptOnThePhone() {
        val s = setup()
        s.dictation.start(DictationRequest("fa-IR"))
        val intent = s.engines.single().intent!!
        assertEquals(RecognizerIntent.ACTION_RECOGNIZE_SPEECH, intent.action)
        assertEquals(
            RecognizerIntent.LANGUAGE_MODEL_FREE_FORM,
            intent.getStringExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL),
        )
        assertTrue(intent.getBooleanExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false))
        assertTrue(intent.getBooleanExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, false))
        assertEquals("fa-IR", intent.getStringExtra(RecognizerIntent.EXTRA_LANGUAGE))

        s.dictation.start()
        assertFalse(
            s.engines.last().intent!!.hasExtra(RecognizerIntent.EXTRA_LANGUAGE),
            "no language: the phone's own",
        )
    }

    @Test
    fun partialResultsLevelsAndTheFinalResultReachTheSession() {
        val s = setup()
        val session = s.dictation.start()
        val engine = s.engines.single()
        engine.partial("call")
        engine.listener!!.onRmsChanged(4f)
        assertEquals("call", session.text.peek())
        assertEquals(0.5f, session.level.peek())
        engine.listener!!.onRmsChanged(-10f)
        assertEquals(0f, session.level.peek())
        engine.results("call mom")
        assertEquals(DictationState.Done("call mom"), session.state.peek())
        assertEquals(listOf("start", "destroy"), engine.calls, "released once it is done")
    }

    @Test
    fun stopFinishesWithTheRecognizersLastWord() {
        val s = setup()
        val session = s.dictation.start()
        val engine = s.engines.single()
        engine.partial("note")
        session.stop()
        assertEquals(DictationState.Finishing, session.state.peek())
        assertEquals(listOf("start", "stop"), engine.calls)
        engine.results("note to self")
        assertEquals(DictationState.Done("note to self"), session.state.peek())
        assertEquals(listOf("start", "stop", "destroy"), engine.calls)
    }

    @Test
    fun cancelStopsTheRecognizerThenReleasesItAndIgnoresWhatComesAfter() {
        val s = setup()
        val session = s.dictation.start()
        val engine = s.engines.single()
        engine.partial("secret")
        session.cancel()
        assertEquals(DictationState.Cancelled, session.state.peek())
        assertEquals("", session.text.peek())
        assertEquals(listOf("start", "cancel", "destroy"), engine.calls)
        engine.results("secret plans")
        engine.listener!!.onError(SpeechRecognizer.ERROR_CLIENT)
        assertEquals(DictationState.Cancelled, session.state.peek())
        assertEquals(listOf("start", "cancel", "destroy"), engine.calls, "released once")
    }

    @Test
    fun recognizerErrorsMapToWhatThePersonCanDoAboutThem() {
        val expected =
            mapOf(
                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS to DictationError.NoPermission,
                SpeechRecognizer.ERROR_SPEECH_TIMEOUT to DictationError.NoSpeech,
                SpeechRecognizer.ERROR_NO_MATCH to DictationError.NoSpeech,
                SpeechRecognizer.ERROR_RECOGNIZER_BUSY to DictationError.Busy,
                SpeechRecognizer.ERROR_TOO_MANY_REQUESTS to DictationError.Busy,
                SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED to DictationError.LanguageNotAvailable,
                SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE to DictationError.LanguageNotAvailable,
                SpeechRecognizer.ERROR_AUDIO to DictationError.Other,
                SpeechRecognizer.ERROR_NETWORK to DictationError.Other,
            )
        for ((code, error) in expected) {
            val s = setup()
            val session = s.dictation.start()
            s.engines.single().listener!!.onError(code)
            assertEquals(DictationState.Failed(error), session.state.peek(), "code $code")
            assertEquals(listOf("start", "destroy"), s.engines.single().calls)
        }
    }

    @Test
    fun withoutARecognizerOrThePermissionNothingIsOpened() {
        val none = setup(available = false)
        assertEquals(
            DictationState.Failed(DictationError.NotAvailable),
            none.dictation.start().state.peek(),
        )
        assertEquals(DictationAvailability.Unavailable, none.dictation.availability.peek())
        assertTrue(none.engines.isEmpty())

        val denied = setup(permitted = false)
        assertEquals(
            DictationState.Failed(DictationError.NoPermission),
            denied.dictation.start().state.peek(),
        )
        assertTrue(denied.engines.isEmpty())

        val broken = setup(failToOpen = true)
        assertEquals(
            DictationState.Failed(DictationError.Other),
            broken.dictation.start().state.peek(),
        )
    }

    @Test
    fun startingAgainCancelsAndReleasesTheRecognizerStillListening() {
        val s = setup()
        val first = s.dictation.start()
        val second = s.dictation.start()
        assertEquals(DictationState.Cancelled, first.state.peek())
        assertEquals(listOf("start", "cancel", "destroy"), s.engines[0].calls)
        assertEquals(DictationState.Listening, second.state.peek())
        assertEquals(listOf("start"), s.engines[1].calls)
    }

    @Test
    fun availabilityRefreshesWhenTheAppReturnsToTheForeground() {
        val s = setup(available = false)
        assertEquals(DictationAvailability.Unavailable, s.dictation.availability.peek())
        s.process.setForeground(false)
        crow.signals.flush()
        s.phone.available = true // the person installed a recognizer meanwhile
        assertEquals(DictationAvailability.Unavailable, s.dictation.availability.peek(), "not polled")
        s.process.setForeground(true)
        crow.signals.flush()
        assertEquals(DictationAvailability.OnDevice, s.dictation.availability.peek())
    }

    @Test
    @Config(sdk = [30])
    fun belowApi31ThereIsNoOnDeviceRecognizer() {
        val process = TestProcessHost().apply { setForeground(true) }
        val dictation = AndroidDictation(process, context)
        assertEquals(DictationAvailability.Unavailable, dictation.availability.peek())
        assertEquals(
            DictationState.Failed(DictationError.NotAvailable),
            dictation.start().state.peek(),
        )
    }

    // --- Recording for a transcription service ------------------------------------------------

    @Test
    fun aStoppedRecordingKeepsItsFileAndACancelledOneLeavesNone() {
        val recorder = FakeVoiceRecorder(audio = byteArrayOf(1, 2, 3), durationMillis = 2_500L)
        val file = tmp.root.resolve("voice.m4a")
        val kept = recorder.start(file)
        recorder.level(0.4f)
        assertEquals(0.4f, kept.level.peek())
        kept.stop()
        assertEquals(VoiceRecordingState.Done(file, 2_500L), kept.state.peek())
        assertEquals(listOf<Byte>(1, 2, 3), file.readBytes().toList())
        assertEquals(0f, kept.level.peek())

        val dropped = recorder.start(file)
        assertFalse(file.exists(), "a new recording replaces the file")
        dropped.cancel()
        assertEquals(VoiceRecordingState.Cancelled, dropped.state.peek())
        assertFalse(file.exists())
    }

    @Test
    fun anEmptyRecordingIsNoSpeechAndFailuresLeaveNoFile() {
        val silent = FakeVoiceRecorder(audio = ByteArray(0))
        val file = tmp.root.resolve("voice.m4a")
        val nothing = silent.start(file)
        nothing.stop()
        assertEquals(VoiceRecordingState.Failed(DictationError.NoSpeech), nothing.state.peek())
        assertFalse(file.exists())

        val recorder = FakeVoiceRecorder()
        val first = recorder.start(file)
        val second = recorder.start(tmp.root.resolve("second.m4a"))
        assertEquals(VoiceRecordingState.Cancelled, first.state.peek(), "one at a time")
        recorder.fail(DictationError.Other)
        assertEquals(VoiceRecordingState.Failed(DictationError.Other), second.state.peek())
        assertFalse(tmp.root.resolve("second.m4a").exists())

        recorder.setPermissionGranted(false)
        assertEquals(
            VoiceRecordingState.Failed(DictationError.NoPermission),
            recorder.start(file).state.peek(),
        )
    }

    @Test
    fun aRecorderThatWroteNothingIsNoSpeech() {
        val file = tmp.root.resolve("voice.m4a")
        val recording = VoiceRecordingCore(file) { 1_000L } // stopped, but no audio on disk
        recording.stop()
        assertEquals(VoiceRecordingState.Failed(DictationError.NoSpeech), recording.state.peek())
        file.writeBytes(ByteArray(0))
        val empty = VoiceRecordingCore(file) { 1_000L }
        empty.stop()
        assertEquals(VoiceRecordingState.Failed(DictationError.NoSpeech), empty.state.peek())
        assertFalse(file.exists())
    }

    @Test
    fun theAndroidRecorderNeedsTheMicrophoneAndCleansUpWhenCancelled() {
        val file = tmp.root.resolve("voice.m4a")
        val denied = AndroidVoiceRecorder(context, hasMicrophonePermission = { false })
        assertEquals(
            VoiceRecordingState.Failed(DictationError.NoPermission),
            denied.start(file).state.peek(),
        )
        val recorder = AndroidVoiceRecorder(context, hasMicrophonePermission = { true })
        val recording = recorder.start(file)
        assertEquals(VoiceRecordingState.Recording, recording.state.peek())
        recording.cancel()
        assertEquals(VoiceRecordingState.Cancelled, recording.state.peek())
        assertFalse(file.exists())
    }

    @Test
    fun aProcessWithoutAndroidGetsTheFakeRecorder() {
        assertIs<FakeVoiceRecorder>(TestProcessHost().voiceRecorder)
    }
}
