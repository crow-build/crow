package crow.raven.backend

import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.util.Base64
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONException
import org.json.JSONObject

/**
 * [Transcriber] for Whisper on fal (`fal-ai/wizper`, Whisper v3 large), over the same queue
 * protocol as [FalImageBackend]: submit, poll the returned `status_url`, fetch the `response_url`,
 * read its `text`.
 *
 * The recording goes inline as a `data:` URI rather than through fal's file storage: a dictation is
 * small (about 4 KB a second), and an inline upload leaves no copy behind on fal's CDN. The
 * language is left to Whisper to detect, so a person can dictate in any language it knows.
 *
 * [apiKey] is read on the worker thread for each recording, so a key saved in Settings applies to
 * the next one. The key never appears in a message.
 */
internal class WhisperTranscriber(
    private val apiKey: () -> String,
    private val queueBase: String = FalQueue.DEFAULT_BASE,
    private val pollIntervalMs: Long = 500L,
    private val executor: ExecutorService = sharedPool,
) : Transcriber {

    override fun transcribe(file: File, onResult: (TranscriptionResult) -> Unit): () -> Unit {
        val cancelled = AtomicBoolean(false)
        val cancelUrl = AtomicReference<String?>(null)
        val key = AtomicReference<String?>(null)
        val connection = AtomicReference<HttpURLConnection?>(null)
        val emit: (TranscriptionResult) -> Unit = { if (!cancelled.get()) onResult(it) }
        val future = executor.submit {
            try {
                run(file, cancelled, cancelUrl, key, connection, emit)
            } finally {
                file.delete()
            }
        }
        return {
            if (cancelled.compareAndSet(false, true)) {
                connection.getAndSet(null)?.disconnect()
                // A job cancelled before it started never runs its own `finally`.
                if (future.cancel(true)) file.delete()
                val url = cancelUrl.get()
                val k = key.get()
                if (url != null && k != null) {
                    executor.submit { runCatching { FalQueue.send("PUT", url, k, body = null) } }
                }
            }
        }
    }

    private fun run(
        file: File,
        cancelled: AtomicBoolean,
        cancelUrl: AtomicReference<String?>,
        keyRef: AtomicReference<String?>,
        connection: AtomicReference<HttpURLConnection?>,
        emit: (TranscriptionResult) -> Unit,
    ) {
        try {
            val key = apiKey().trim()
            if (key.isEmpty()) {
                emit(failed(TranscriptionFailure.MissingKey, "Add a fal key to use Whisper."))
                return
            }
            keyRef.set(key)
            val submitted =
                FalQueue.call(
                    "POST",
                    "$queueBase/$MODEL",
                    key,
                    submitBody(file.readBytes()),
                    connection,
                    cancelled,
                ) ?: return
            if (submitted.status !in 200..299) {
                emit(failureFor(submitted, key))
                return
            }
            val job = JSONObject(submitted.body)
            cancelUrl.set(job.optString("cancel_url").ifEmpty { null })
            val statusUrl = job.getString("status_url")
            val responseUrl = job.getString("response_url")

            while (true) {
                if (cancelled.get()) return
                val polled =
                    FalQueue.call("GET", statusUrl, key, body = null, connection, cancelled)
                        ?: return
                if (polled.status !in 200..299) {
                    emit(failureFor(polled, key))
                    return
                }
                if (JSONObject(polled.body).optString("status") == "COMPLETED") break
                Thread.sleep(pollIntervalMs)
            }

            val result =
                FalQueue.call("GET", responseUrl, key, body = null, connection, cancelled) ?: return
            if (result.status !in 200..299) {
                emit(failureFor(result, key))
                return
            }
            val text = JSONObject(result.body).optString("text").trim()
            emit(
                if (text.isEmpty()) {
                    failed(TranscriptionFailure.NoSpeech, "Whisper heard no words. Try again.")
                } else {
                    TranscriptionResult.Text(text)
                }
            )
        } catch (_: InterruptedException) {
            // Cancelled while waiting between polls.
        } catch (t: Throwable) {
            if (cancelled.get() || Thread.currentThread().isInterrupted) return
            emit(
                when (t) {
                    is IOException ->
                        failed(
                            TranscriptionFailure.Network,
                            "Couldn't reach fal. Check your connection and try again.",
                        )
                    is JSONException ->
                        failed(
                            TranscriptionFailure.Server,
                            "fal sent a response this app doesn't understand. Try again.",
                        )
                    else ->
                        failed(
                            TranscriptionFailure.Server,
                            "Something went wrong while transcribing. Try again.",
                        )
                }
            )
        }
    }

    internal companion object {
        const val MODEL: String = "fal-ai/wizper"

        /** Daemon threads, so a transcription in flight never keeps the process alive. */
        private val sharedPool: ExecutorService by lazy {
            Executors.newCachedThreadPool { r ->
                Thread(r, "raven-whisper").apply { isDaemon = true }
            }
        }

        /**
         * The submit body: the AAC recording as a `data:` URI, transcribed (not translated), with
         * `language` null so Whisper detects it rather than assuming English.
         */
        fun submitBody(audio: ByteArray): String =
            JSONObject()
                .put(
                    "audio_url",
                    "data:audio/mp4;base64," + Base64.getEncoder().encodeToString(audio),
                )
                .put("task", "transcribe")
                .put("language", JSONObject.NULL)
                .toString()

        private fun failed(failure: TranscriptionFailure, message: String) =
            TranscriptionResult.Failed(failure, message)

        /**
         * 401/403 → the key; anything else fal refuses or fails → [TranscriptionFailure.Server].
         */
        private fun failureFor(response: FalQueue.Response, apiKey: String): TranscriptionResult {
            if (response.status == 401 || response.status == 403) {
                return failed(
                    TranscriptionFailure.InvalidKey,
                    "fal rejected the key. Check your fal key in Settings.",
                )
            }
            val detail =
                FalQueue.errorDetails(response.body)
                    .firstNotNullOfOrNull { it.optString("msg").ifEmpty { null } }
                    ?.replace(apiKey, "<key>")
                    ?.take(200)
            return failed(
                TranscriptionFailure.Server,
                "fal couldn't transcribe this (HTTP ${response.status}" +
                    (detail?.let { ": $it" } ?: "") +
                    "). Try again.",
            )
        }
    }
}
