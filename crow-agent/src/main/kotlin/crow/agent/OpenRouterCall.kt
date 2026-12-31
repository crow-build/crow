package crow.agent

import crow.schema.JsonParser
import crow.schema.JsonValue
import crow.schema.ParseResult
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URI
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async

/**
 * One POST to OpenRouter, readable by the thread that reads it and stoppable from any other.
 * [OpenRouterProvider] and [OpenRouterWebSearch] share it, so both cancel at once, classify errors
 * the same way and never let the API key into a message.
 *
 * @param read Turns a successful response into the result; runs on the reading thread.
 */
internal class OpenRouterCall<T>(
    private val endpoint: String,
    private val apiKey: String,
    private val appTitle: String,
    private val connectTimeoutMs: Int,
    private val readTimeoutMs: Int,
    private val model: String,
    private val accept: String,
    private val body: () -> String,
    private val read: OpenRouterCall<T>.(HttpURLConnection) -> T,
) {
    private val opened = AtomicReference<HttpURLConnection?>(null)
    private val gate = Any()
    private var stopped = false

    /**
     * Sends the request and waits for its result. A blocked socket read doesn't notice
     * cancellation, and a model can think for minutes without sending a byte. So the read runs on
     * its own, and a Stop leaves it behind at once.
     */
    suspend fun await(): T {
        val reading = CoroutineScope(Dispatchers.IO).async { run() }
        try {
            return reading.await()
        } catch (e: CancellationException) {
            stop()
            reading.cancel()
            throw e
        }
    }

    /** Runs [block] unless the call was stopped; a stop waits for a running [block]. */
    fun ifRunning(block: () -> Unit) {
        synchronized(gate) { if (!stopped) block() }
    }

    /** Throws the cancellation once the call was stopped. */
    fun ensureRunning() {
        if (synchronized(gate) { stopped }) throw CancellationException("Stopped")
    }

    /** Ends the call: no more events, and the socket closes so OpenRouter stops generating. */
    private fun stop() {
        synchronized(gate) { stopped = true }
        // On a desktop JVM closing waits for the read it interrupts, so it gets its own thread.
        opened.get()?.let { connection ->
            thread(isDaemon = true, name = "openrouter-stop") { runCatching { connection.disconnect() } }
        }
    }

    private fun run(): T {
        try {
            val connection =
                (URI(endpoint).toURL().openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    doOutput = true
                    connectTimeout = connectTimeoutMs
                    readTimeout = readTimeoutMs
                    setRequestProperty("Authorization", "Bearer $apiKey")
                    setRequestProperty("Content-Type", "application/json")
                    setRequestProperty("Accept", accept)
                    setRequestProperty("X-OpenRouter-Title", appTitle)
                }
            opened.set(connection)
            ensureRunning()
            connection.outputStream.use { out -> out.write(body().toByteArray(Charsets.UTF_8)) }
            val status = connection.responseCode
            if (status !in 200..299) {
                val errBody = connection.errorStream?.use(InputStream::readAllText).orEmpty()
                val retryAfter = connection.getHeaderField("Retry-After")?.trim()?.toLongOrNull()
                val error = (JsonParser.parse(errBody) as? ParseResult.Success)?.value?.let {
                    (it as? JsonValue.Obj)?.fields?.get("error") as? JsonValue.Obj
                }
                throw OpenRouterProvider.failure(status, error, retryAfter, model)
            }
            return read(connection)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // A Stop disconnects the socket mid-read: whatever the read threw, that's the
            // cancel, not a network failure.
            ensureRunning()
            throw when (e) {
                is ModelProviderException -> {
                    val safeMsg = VaultPlaceholders.redactSecrets(e.message ?: "Provider error", listOf(apiKey))
                    if (safeMsg == e.message) e
                    else ModelProviderException(safeMsg, e.httpStatus, e.cause, e.kind, e.retryAfterSeconds)
                }
                is SocketTimeoutException ->
                    ModelProviderException(
                        "The connection timed out. Check your network and retry.",
                        cause = e,
                        kind = ModelErrorKind.Network,
                    )
                is IOException ->
                    ModelProviderException(
                        "Couldn't reach OpenRouter. Check your connection and retry.",
                        cause = e,
                        kind = ModelErrorKind.Network,
                    )
                else -> e
            }
        } finally {
            opened.get()?.disconnect()
        }
    }
}

/** All of this stream as UTF-8 text; the caller closes it. */
internal fun InputStream.readAllText(): String = bufferedReader(Charsets.UTF_8).readText()
