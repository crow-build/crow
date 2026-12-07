package crow.raven.backend

import crow.raven.data.ChatErrorKind
import crow.raven.data.ImageSize
import crow.schema.JsonValue
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * [ImageBackend] for fal.ai's queue API, over plain [HttpURLConnection] and `org.json` like
 * [OpenRouterBackend]:
 *
 * 1. Submit: `POST https://queue.fal.run/<model>` with `Authorization: Key <key>`.
 * 2. Poll the `status_url` the submit returned (IN_QUEUE with a position, IN_PROGRESS, COMPLETED)
 *    every [pollIntervalMs]. Polling, not the SSE status stream: one short request a second is
 *    simpler to cancel and to recover from than a held-open stream, for a job of a few seconds.
 * 3. Fetch the `response_url`, then download `images[0].url` into the request's file right away:
 *    fal's media links expire and are then deleted.
 *
 * The status, result and cancel URLs are always the ones submit returned; fal's docs warn that
 * building them from the model path fails. Cancel sends `PUT cancel_url` and reports nothing after.
 * The key never appears in a message.
 */
public class FalImageBackend(
    private val queueBase: String = DEFAULT_QUEUE_BASE,
    private val pollIntervalMs: Long = 1_000L,
    private val executor: ExecutorService? = null,
) : ImageBackend, AutoCloseable {

    private val ownExecutor: ExecutorService? =
        if (executor != null) {
            null
        } else {
            Executors.newCachedThreadPool { r -> Thread(r, "raven-fal").apply { isDaemon = true } }
        }

    /** Full submission URL used for [model] (`RAVEN-R7.md` §7 privacy receipt destination). */
    public fun endpointFor(model: String): String = "$queueBase/$model"

    override fun generate(request: ImageRequest, onEvent: (ImageEvent) -> Unit): StreamHandle {
        val cancelled = AtomicBoolean(false)
        val cancelUrl = AtomicReference<String?>(null)
        val connection = AtomicReference<HttpURLConnection?>(null)
        val pool = executor ?: requireNotNull(ownExecutor)
        val emit: (ImageEvent) -> Unit = { if (!cancelled.get()) onEvent(it) }
        val future = pool.submit { run(request, cancelled, cancelUrl, connection, emit) }
        return StreamHandle {
            if (cancelled.compareAndSet(false, true)) {
                connection.getAndSet(null)?.disconnect()
                future.cancel(true)
                // Tell fal to drop the job too, so it isn't generated (and billed) for nothing.
                cancelUrl.get()?.let { url ->
                    pool.submit { runCatching { send("PUT", url, request.apiKey, body = null) } }
                }
            }
        }
    }

    private fun run(
        request: ImageRequest,
        cancelled: AtomicBoolean,
        cancelUrl: AtomicReference<String?>,
        connection: AtomicReference<HttpURLConnection?>,
        emit: (ImageEvent) -> Unit,
    ) {
        try {
            val submitted =
                call(
                    "POST",
                    "$queueBase/${request.model}",
                    request.apiKey,
                    submitBody(request.model, request.prompt),
                    connection,
                    cancelled,
                ) ?: return
            if (submitted.status !in 200..299) {
                emit(failureFor(submitted, request.apiKey))
                return
            }
            val job = JSONObject(submitted.body)
            cancelUrl.set(job.optString("cancel_url").ifEmpty { null })
            val statusUrl = job.getString("status_url")
            val responseUrl = job.getString("response_url")
            emit(ImageEvent.Queued(job.optIntOrNull("queue_position")))

            var lastPosition: Int? = job.optIntOrNull("queue_position")
            var running = false
            while (true) {
                if (cancelled.get()) return
                val polled =
                    call("GET", statusUrl, request.apiKey, body = null, connection, cancelled)
                        ?: return
                if (polled.status !in 200..299) {
                    emit(failureFor(polled, request.apiKey))
                    return
                }
                val status = JSONObject(polled.body)
                when (status.optString("status")) {
                    "IN_QUEUE" -> {
                        val position = status.optIntOrNull("queue_position")
                        if (position != lastPosition) emit(ImageEvent.Queued(position))
                        lastPosition = position
                    }
                    "IN_PROGRESS" ->
                        if (!running) {
                            running = true
                            emit(ImageEvent.Running)
                        }
                    "COMPLETED" -> break
                }
                Thread.sleep(pollIntervalMs)
            }

            val result =
                call("GET", responseUrl, request.apiKey, body = null, connection, cancelled)
                    ?: return
            if (result.status !in 200..299) {
                emit(failureFor(result, request.apiKey))
                return
            }
            val image = JSONObject(result.body).optJSONArray("images")?.optJSONObject(0)
            val url = image?.optString("url").orEmpty()
            if (url.isEmpty()) {
                emit(imageError(ChatErrorKind.Server, "fal returned no image. Please retry."))
                return
            }
            download(url, request.outputFile, connection, cancelled) ?: return
            if (cancelled.get()) return
            // The file's own size: fal leaves width and height out for image_size "auto".
            val (width, height) =
                ImageSize.of(request.outputFile)
                    ?: ((image?.optInt("width") ?: 0) to (image?.optInt("height") ?: 0))
            emit(ImageEvent.Completed(request.outputFile, width, height))
        } catch (_: InterruptedException) {
            // Cancelled while waiting between polls.
        } catch (t: Throwable) {
            if (cancelled.get() || Thread.currentThread().isInterrupted) return
            emit(
                when (t) {
                    is SocketTimeoutException ->
                        imageError(
                            ChatErrorKind.Network,
                            "The connection timed out. Check your network and retry.",
                        )
                    is IOException ->
                        imageError(
                            ChatErrorKind.Network,
                            "Couldn't reach fal. Check your connection and retry.",
                        )
                    is JSONException ->
                        imageError(
                            ChatErrorKind.Server,
                            "fal sent a response this app doesn't understand. Please retry.",
                        )
                    else ->
                        imageError(
                            ChatErrorKind.Server,
                            "Unexpected error while making the image. Please retry.",
                        )
                }
            )
        }
    }

    private class Response(val status: Int, val body: String)

    private fun call(
        method: String,
        url: String,
        apiKey: String,
        body: String?,
        connectionRef: AtomicReference<HttpURLConnection?>,
        cancelled: AtomicBoolean,
    ): Response? {
        if (cancelled.get()) return null
        val c = open(method, url, apiKey, body != null)
        connectionRef.set(c)
        try {
            if (body != null) c.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val status = c.responseCode
            val stream = if (status in 200..299) c.inputStream else c.errorStream
            val text = stream?.use { it.bufferedReader(Charsets.UTF_8).readText() }.orEmpty()
            return if (cancelled.get()) null else Response(status, text)
        } finally {
            connectionRef.compareAndSet(c, null)
            c.disconnect()
        }
    }

    /**
     * Writes the image to a temporary file and renames it, so a cut-off download leaves nothing.
     */
    private fun download(
        url: String,
        target: File,
        connectionRef: AtomicReference<HttpURLConnection?>,
        cancelled: AtomicBoolean,
    ): Unit? {
        if (cancelled.get()) return null
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, target.name + ".part")
        val c = URL(url).openConnection() as HttpURLConnection
        connectionRef.set(c)
        try {
            c.connectTimeout = CONNECT_TIMEOUT_MS
            c.readTimeout = READ_TIMEOUT_MS
            if (c.responseCode !in 200..299)
                throw IOException("image download failed with HTTP ${c.responseCode}")
            c.inputStream.use { input -> tmp.outputStream().use { input.copyTo(it) } }
            if (cancelled.get()) {
                tmp.delete()
                return null
            }
            if (!tmp.renameTo(target)) throw IOException("couldn't store the image")
            return Unit
        } finally {
            connectionRef.compareAndSet(c, null)
            c.disconnect()
            tmp.delete()
        }
    }

    /** Shuts down this backend's own worker pool. */
    override fun close() {
        ownExecutor?.shutdownNow()
    }

    public companion object {
        public const val DEFAULT_QUEUE_BASE: String = "https://queue.fal.run"

        private const val CONNECT_TIMEOUT_MS = 15_000
        private const val READ_TIMEOUT_MS = 60_000

        /**
         * The submit body for [model]: every fal text-to-image model takes a `prompt`; the GPT
         * Image models also get their own size, quality and format. Others keep their defaults,
         * since their size inputs differ (and a field a model doesn't know can be rejected).
         */
        internal fun submitBody(model: String, prompt: String): String {
            val fields = linkedMapOf<String, JsonValue>("prompt" to JsonValue.Str(prompt))
            if (model.startsWith("openai/gpt-image")) {
                fields["image_size"] = JsonValue.Str("auto")
                fields["quality"] = JsonValue.Str("high")
                fields["num_images"] = JsonValue.Number("1")
                fields["output_format"] = JsonValue.Str("png")
            }
            return JsonValue.Obj(fields).toJsonString()
        }

        private fun open(
            method: String,
            url: String,
            apiKey: String,
            hasBody: Boolean,
        ): HttpURLConnection =
            (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = method
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                setRequestProperty("Authorization", "Key $apiKey")
                setRequestProperty("Accept", "application/json")
                if (hasBody) {
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json")
                }
            }

        private fun send(method: String, url: String, apiKey: String, body: String?) {
            val c = open(method, url, apiKey, body != null)
            try {
                if (body != null) c.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                c.responseCode
            } finally {
                c.disconnect()
            }
        }

        /**
         * fal errors: 401/403 → the key; 422 whose `detail` holds `type: content_policy_violation`
         * → a refusal (the `detail` can be an array or a single object, and only `type` is
         * reliable, never `msg`); 429 and 5xx → retry; other 4xx → the request.
         */
        private fun failureFor(response: Response, apiKey: String): ImageEvent {
            val details = errorDetails(response.body)
            if (
                response.status == 422 &&
                    details.any { it.optString("type") == "content_policy_violation" }
            ) {
                return ImageEvent.Refused(
                    "fal's safety check declined this prompt. Try describing it differently."
                )
            }
            val message =
                details
                    .firstNotNullOfOrNull { it.optString("msg").ifEmpty { null } }
                    ?.replace(apiKey, "<key>")
                    ?.take(200)
            return when (response.status) {
                401,
                403 ->
                    imageError(
                        ChatErrorKind.Auth,
                        "fal rejected the key. Check your fal key in Settings.",
                    )
                429 ->
                    imageError(
                        ChatErrorKind.RateLimit,
                        "fal is rate limiting. Please wait a moment and retry.",
                    )
                in 400..499 ->
                    imageError(
                        ChatErrorKind.InvalidRequest,
                        "fal rejected the request" + (message?.let { " ($it)" } ?: "") + ".",
                    )
                else ->
                    imageError(
                        ChatErrorKind.Server,
                        "fal had a problem (HTTP ${response.status}). Please retry.",
                    )
            }
        }

        private fun errorDetails(body: String): List<JSONObject> {
            val parsed =
                try {
                    if (body.trimStart().startsWith("[")) JSONArray(body) else JSONObject(body)
                } catch (_: JSONException) {
                    return emptyList()
                }
            val detail: Any? =
                when (parsed) {
                    is JSONArray -> parsed
                    is JSONObject -> parsed.opt("detail")
                    else -> null
                }
            return when (detail) {
                is JSONArray -> (0 until detail.length()).mapNotNull { detail.optJSONObject(it) }
                is JSONObject -> listOf(detail)
                else -> emptyList()
            }
        }

        private fun JSONObject.optIntOrNull(key: String): Int? =
            if (has(key) && !isNull(key)) optInt(key) else null
    }
}
