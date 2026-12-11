package crow.raven.backend

import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * The HTTP calls fal's queue API needs, shared by [FalImageBackend] and [WhisperTranscriber]: every
 * call sends `Authorization: Key <key>`, and a call made while a job is being cancelled returns
 * `null` so the caller stops without reporting anything.
 */
internal object FalQueue {
    const val DEFAULT_BASE: String = "https://queue.fal.run"

    const val CONNECT_TIMEOUT_MS: Int = 15_000
    const val READ_TIMEOUT_MS: Int = 60_000

    class Response(val status: Int, val body: String)

    /**
     * One request; [connectionRef] holds the open connection so a cancel can cut it. Returns `null`
     * when [cancelled] is set before or during the call.
     */
    fun call(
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

    /** A fire-and-forget request, such as `PUT cancel_url`. */
    fun send(method: String, url: String, apiKey: String, body: String?) {
        val c = open(method, url, apiKey, body != null)
        try {
            if (body != null) c.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            c.responseCode
        } finally {
            c.disconnect()
        }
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

    /**
     * The objects of an error body's `detail`, which fal sends as an array, a single object, or a
     * bare array; anything else (a string, broken JSON) gives none.
     */
    fun errorDetails(body: String): List<JSONObject> {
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

    fun JSONObject.optIntOrNull(key: String): Int? =
        if (has(key) && !isNull(key)) optInt(key) else null
}
