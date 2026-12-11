# Raven: voice dictation in the composer

**Status:** design, 2026-12-10. **Why now:** the founder ("I can't live without it"). This is the one new feature allowed while performance comes first ([ROADMAP](../ROADMAP.md), "Now — Raven performance"). Speech replies stay after version 1 ([RAVEN.md](RAVEN.md)).

## What the person sees

- **The mic button.** A round mic button sits in the composer beside send. Tapping it starts listening, and the button becomes a stop button.
- **On this phone:** the words appear in the field as they are spoken.
- **Whisper:** a small pulse follows the voice while it records. The text lands when the person stops.
- **Stopping.** Stop puts the text at the cursor; the reply is not sent. The person reads it and sends it themselves.
- **Cancelling.** Leaving the conversation, sending, or tapping into the field and typing cancels the dictation and keeps what was already in the field.
- **Problems.** These show as one short line above the composer, never a dialog:
  - **No microphone permission:** with a "Allow" action that asks once, and opens App info once Android stops asking.
  - **On this phone can't do the language offline:** with "Use Whisper" opening the setting.
  - **Nothing was heard.**
  - **Whisper needs a fal key, or the network failed.**

## The two recognizers (founder, 2026-12-10)

Settings → **Dictation** offers two choices:

| Choice | How | Cost | Privacy |
|---|---|---|---|
| **On this phone** (default) | Android `SpeechRecognizer`, on-device only | Free, no key | Audio never leaves the phone |
| **Whisper on fal** | Record, then transcribe with the person's own fal key (the one images use) | Billed to the person's fal account | Audio goes to fal, like image prompts do |

"On this phone" never falls back to Android's network recognizer: that would send audio to Google without the person choosing it.
- **API 31+:** it uses `SpeechRecognizer.createOnDeviceSpeechRecognizer`. A language the phone can't do offline comes back as an error from the recognizer (`ERROR_LANGUAGE_NOT_SUPPORTED` or `ERROR_LANGUAGE_UNAVAILABLE`), shown as "not available offline" with "Use Whisper". No separate language check (`checkRecognitionSupport`, API 33+) runs first: the error says the same thing, one tap later, on every API level.
- **Below 31:** on-device recognition isn't available, so the setting says so and points to Whisper.

Whisper covers languages the phone can't do offline (Persian on most phones).

The recording is never kept. It lives in the app's cache only while it uploads and is deleted right after, on success, failure or cancel.

## Core: `crow-system`

Speech-to-text is a phone capability any Crow app may want, so the recognizer lives in `crow-system`. It follows the `Biometrics` pattern:
- an interface;
- `DictationProcessKey`;
- `ProcessHost.dictation`, which is the Android implementation on a `CrowApplication` and a `FakeDictation` elsewhere.

```kotlin
public interface Dictation {
    /** Whether this phone can recognize speech on-device at all. */
    public val availability: Read<DictationAvailability> // OnDevice, Unavailable
    /** Starts listening on the main thread; one session at a time. */
    public fun start(request: DictationRequest = DictationRequest()): DictationSession
}

public data class DictationRequest(val languageTag: String? = null) // null: the phone's language

public interface DictationSession {
    public val text: Read<String>          // partial results, then the final text
    public val level: Read<Float>          // 0..1, for the pulse
    public val state: Read<DictationState> // Listening, Finishing, Done(text), Failed(error)
    public fun stop()                      // finish and deliver the text
    public fun cancel()                    // drop everything
}

public enum class DictationError { NoPermission, NotAvailable, LanguageNotAvailable, NoSpeech, Busy, Other }
```

Recording for Whisper is the second capability: `VoiceRecorder` (same pattern) records AAC to a file the caller owns and exposes `level`. Raven turns its file into text with fal.

`crow-system` doesn't declare `RECORD_AUDIO`: every app using it would then ask for the microphone. Raven declares it in `crow.jsonc`.

The `RECORD_AUDIO` prompt uses the existing screen-level `rememberPermissionState`, because Android shows that dialog over an activity. `crow-system` only reads the status.

## Raven

- `DictationSettings`: the choice, saved like the other settings. The default is "On this phone".
- `WhisperTranscriber`: fal's queue API for `fal-ai/wizper` (Whisper v3 large), with the same `Authorization: Key` submit and poll that `FalImageBackend` uses.
  - The input is `{"audio_url": "data:audio/mp4;base64,…", "task": "transcribe", "language": null}`. `language` must be sent as `null` to auto-detect, because fal's default is English.
  - The output's `text` is the transcript.
  - Recordings are AAC in MP4 (`.m4a`, one of fal's listed formats).
  - It deletes the file in `finally`.
- `ComposerDictation`: one state holder for the composer. It owns at most one session, merges partial text into the field at the cursor, and cancels on leave or send.

## Tests

Each test is proved by breaking the code it guards.
- `FakeDictation` drives a scripted session through listening, partial results, done, and each error.
- The Android implementation maps recognizer callbacks to `DictationState`. It uses a small internal seam over `SpeechRecognizer` and runs under Robolectric.
- Raven headless tests:
  - The mic starts a session.
  - Partial text shows in the field.
  - Stop inserts the text without sending.
  - Send or leaving the screen cancels.
  - Denied permission shows its line.
  - "Not available offline" offers Whisper.
  - The setting survives a restart.
  - No subscribers are left after unmount.
- `WhisperTranscriber` runs against a local fake server. It checks the request shape and the key header, plus success, a 401, and a network error. In every case, the audio file is gone afterwards.
