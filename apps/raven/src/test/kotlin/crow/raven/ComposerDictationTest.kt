@file:OptIn(crow.signals.SignalInspection::class)

package crow.raven

import crow.raven.backend.Transcriber
import crow.raven.backend.TranscriptionFailure
import crow.raven.backend.TranscriptionResult
import crow.raven.conversation.ComposerDictation
import crow.raven.conversation.DictationProblem
import crow.raven.conversation.DictationProblemAction
import crow.raven.data.DictationEngine
import crow.runtime.TextRange
import crow.runtime.TextState
import crow.signals.flush
import crow.signals.root
import crow.signals.signal
import crow.signals.subscriberCount
import crow.system.DictationAvailability
import crow.system.DictationError
import crow.system.DictationState
import crow.system.FakeDictation
import crow.system.FakeVoiceRecorder
import java.io.File
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.After
import org.junit.Test

/**
 * [ComposerDictation] against the crow-system fakes: where the words land in the composer, what
 * ends a session, and what each failure shows.
 */
class ComposerDictationTest {

    private val dir: File = Files.createTempDirectory("composer-dictation").toFile()
    private val audioFile = File(dir, "dictation.m4a")
    private val composer = TextState("")
    private val phone = FakeDictation()
    private val recorder = FakeVoiceRecorder()
    private val engine = signal(DictationEngine.OnDevice)

    /** A transcriber the test answers by hand, as a worker thread would. */
    private inner class ManualTranscriber : Transcriber {
        val files = ArrayList<File>()
        var answer: ((TranscriptionResult) -> Unit)? = null
        var cancels = 0

        override fun transcribe(file: File, onResult: (TranscriptionResult) -> Unit): () -> Unit {
            files += file
            answer = onResult
            return { cancels++ }
        }
    }

    private val transcriber = ManualTranscriber()
    private var dispose: () -> Unit = {}

    private val dictation: ComposerDictation = root { d ->
        dispose = d
        ComposerDictation(
            composer = composer,
            dictation = phone,
            recorder = recorder,
            transcriber = transcriber,
            engine = engine,
            audioFile = audioFile,
            post = { it() },
        )
    }

    @After
    fun tearDown() {
        dispose()
        dir.deleteRecursively()
    }

    private fun typed(text: String, caret: Int = text.length) {
        composer.edit {
            replace(0, length, text)
            select(caret)
        }
        flush()
    }

    private fun startAndHear(vararg partials: String) {
        dictation.start()
        flush()
        partials.forEach {
            phone.partial(it)
            flush()
        }
    }

    @Test
    fun wordsAppearAsTheyAreSpokenAndStopKeepsThemUnsent() {
        startAndHear("hello", "hello there")
        assertTrue(dictation.listening.peek())
        assertEquals("hello there", composer.text)

        dictation.stop()
        assertEquals(DictationState.Finishing, phone.current?.state?.peek())
        phone.finish("Hello there.")
        flush()
        assertEquals("Hello there.", composer.text)
        assertEquals(TextRange(12, 12), composer.selection)
        assertFalse(dictation.listening.peek())
        assertNull(dictation.problem.peek())
    }

    @Test
    fun wordsGoInAtTheCaretWithASpaceOnEachSide() {
        typed("Meet atthe park", caret = 7)
        startAndHear("noon")
        assertEquals("Meet at noon the park", composer.text)
        phone.partial("half past noon")
        flush()
        assertEquals("Meet at half past noon the park", composer.text)
        phone.finish()
        flush()
        assertEquals("Meet at half past noon the park", composer.text)
        assertEquals(TextRange(22, 22), composer.selection, "the caret lands after the words")
    }

    @Test
    fun typingEndsDictationAndKeepsTheField() {
        startAndHear("draft")
        composer.edit { insert(length, "!") }
        flush()
        assertFalse(dictation.listening.peek())
        assertEquals(DictationState.Cancelled, phone.current?.state?.peek())
        phone.partial("late words")
        flush()
        assertEquals("draft!", composer.text)
    }

    @Test
    fun movingTheCaretKeepsListening() {
        startAndHear("first words")
        composer.edit { select(0) }
        flush()
        assertTrue(dictation.listening.peek())
        phone.partial("first words and more")
        flush()
        assertEquals("first words and more", composer.text)
    }

    @Test
    fun cancelOnSendKeepsTheTextAndCutsTheMic() {
        startAndHear("send me")
        dictation.cancel()
        flush()
        assertEquals(DictationState.Cancelled, phone.current?.state?.peek())
        assertFalse(dictation.listening.peek())
        assertEquals("send me", composer.text)
    }

    @Test
    fun aMissingPermissionAsksForTheMicrophone() {
        phone.setPermissionGranted(false)
        dictation.start()
        flush()
        assertEquals(DictationProblem.NoPermission, dictation.problem.peek())
        assertEquals(DictationProblemAction.AllowMicrophone, dictation.problem.peek()?.action)
        assertFalse(dictation.listening.peek())
    }

    @Test
    fun noOfflineRecognizerOffersWhisper() {
        phone.setAvailability(DictationAvailability.Unavailable)
        dictation.start()
        flush()
        assertEquals(DictationProblem.NoRecognizer, dictation.problem.peek())
        assertEquals(DictationProblemAction.UseWhisper, dictation.problem.peek()?.action)

        startAndHear()
        phone.fail(DictationError.LanguageNotAvailable)
        flush()
        assertEquals(DictationProblemAction.UseWhisper, dictation.problem.peek()?.action)
    }

    @Test
    fun theNextStartClearsTheProblem() {
        dictation.start()
        flush()
        phone.fail(DictationError.Busy)
        flush()
        assertEquals(DictationProblem.Busy, dictation.problem.peek())
        dictation.start()
        flush()
        assertNull(dictation.problem.peek())
        assertTrue(dictation.listening.peek())
    }

    @Test
    fun whisperRecordsThenWritesTheTranscript() {
        engine.value = DictationEngine.Whisper
        typed("Note:")
        dictation.start()
        flush()
        assertEquals(listOf(audioFile), recorder.files)
        assertTrue(phone.requests.isEmpty(), "Whisper never opens the phone's recognizer")

        dictation.stop()
        flush()
        assertEquals(listOf(audioFile), transcriber.files)
        assertFalse(dictation.listening.peek())
        assertTrue(dictation.transcribing.peek())

        transcriber.answer?.invoke(TranscriptionResult.Text("buy milk"))
        flush()
        assertEquals("Note: buy milk", composer.text)
        assertFalse(dictation.transcribing.peek())
    }

    @Test
    fun aMissingFalKeyAsksForOne() {
        engine.value = DictationEngine.Whisper
        dictation.start()
        dictation.stop()
        flush()
        transcriber.answer?.invoke(
            TranscriptionResult.Failed(TranscriptionFailure.InvalidKey, "rejected")
        )
        flush()
        assertEquals(DictationProblem.NeedsFalKey, dictation.problem.peek())
        assertEquals(DictationProblemAction.AddFalKey, dictation.problem.peek()?.action)
    }

    @Test
    fun aTranscriptThatArrivesAfterCancelIsDropped() {
        engine.value = DictationEngine.Whisper
        dictation.start()
        dictation.stop()
        flush()
        typed("typed instead")
        assertEquals(1, transcriber.cancels, "typing cancels the transcription")
        transcriber.answer?.invoke(TranscriptionResult.Text("late"))
        flush()
        assertEquals("typed instead", composer.text)
        assertFalse(dictation.transcribing.peek())
    }

    @Test
    fun leavingTheScreenEndsTheSessionAndLeavesNoSubscribers() {
        startAndHear("bye")
        val session = checkNotNull(phone.current)
        dictation.level.peek()
        dispose()
        flush()
        assertEquals(DictationState.Cancelled, session.state.peek())
        assertEquals(0, subscriberCount(session.text))
        assertEquals(0, subscriberCount(session.state))
        composer.edit { insert(length, "?") }
        assertEquals("bye?", composer.text, "no listener left to react to typing")
    }
}
