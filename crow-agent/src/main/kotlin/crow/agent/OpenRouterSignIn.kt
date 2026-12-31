package crow.agent

import crow.schema.JsonParser
import crow.schema.JsonValue
import crow.schema.ParseResult
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/**
 * Gets an OpenRouter API key by having the person sign in to OpenRouter in their browser, so they
 * never copy a key by hand and the app never sees their password.
 *
 * This is OpenRouter's OAuth flow with PKCE. [connect] opens a sign-in page, waits for the browser
 * to come back to a small server on `127.0.0.1` that lives only for that sign-in, and exchanges
 * the one-time code for a key on the person's own account. The code is useless to anyone who sees
 * it: only this object holds the verifier it was made with, and a request without this sign-in's
 * random `state` is turned away.
 *
 * ```
 * val key = OpenRouterSignIn(appName = "Raven", returnUrl = "raven://connected")
 *     .connect { url -> context.openUrl(url) }
 * ```
 */
public class OpenRouterSignIn(
    /** Names the new key in the person's OpenRouter account, and the app on the final page. */
    private val appName: String,
    /**
     * A deep link into the app. The browser follows it when the sign-in is done, so the person
     * lands back where they started; without one the page asks them to switch back.
     */
    private val returnUrl: String? = null,
    private val authorizeUrl: String = "https://openrouter.ai/auth",
    private val exchangeUrl: String = "https://openrouter.ai/api/v1/auth/keys",
    /** How long the person has; OpenRouter's code itself expires after ten minutes. */
    private val timeoutMillis: Long = 10 * 60_000L,
) {
    /**
     * Runs one sign-in and returns the new API key. [openBrowser] shows the page and returns
     * whether it could (`Context.openUrl` in `crow-ui`). Cancelling the caller closes the server.
     *
     * @throws ModelProviderException with a message for the person when there is no browser, they
     *   declined, nothing came back in time, or OpenRouter refused the code.
     */
    public suspend fun connect(openBrowser: (url: String) -> Boolean): String =
        withContext(Dispatchers.IO) {
            val verifier = randomToken()
            val state = randomToken()
            val server =
                try {
                    ServerSocket(0, BACKLOG, InetAddress.getByName(LOOPBACK))
                } catch (e: IOException) {
                    throw ModelProviderException(
                        "Couldn't start the sign-in on this device. Please try again.",
                        cause = e,
                        kind = ModelErrorKind.Network,
                    )
                }
            val code =
                server.use {
                    if (!openBrowser(signInUrl(verifier, state, server.localPort))) {
                        throw ModelProviderException(
                            "No browser is available to sign in with. You can paste an API key instead.",
                            kind = ModelErrorKind.InvalidRequest,
                        )
                    }
                    try {
                        withTimeout(timeoutMillis) { awaitCode(server, state) }
                    } catch (e: TimeoutCancellationException) {
                        // The caller's own cancellation is not a timeout: let that one through.
                        currentCoroutineContext().ensureActive()
                        throw ModelProviderException(
                            "The sign-in wasn't finished in time. Please try again.",
                            cause = e,
                            kind = ModelErrorKind.Auth,
                        )
                    }
                }
            runInterruptible { exchange(code, verifier) }
        }

    private fun signInUrl(verifier: String, state: String, port: Int): String =
        authorizeUrl +
            "?callback_url=" + encode("http://$LOOPBACK:$port$CALLBACK_PATH") +
            "&code_challenge=" + challenge(verifier) +
            "&code_challenge_method=S256" +
            "&key_label=" + encode(appName) +
            "&state=" + state

    /** Serves the browser until it brings the code, ignoring anything else that connects. */
    private suspend fun awaitCode(server: ServerSocket, state: String): String {
        // accept() doesn't notice cancellation, so it waits in short steps.
        server.soTimeout = ACCEPT_STEP_MS
        while (true) {
            currentCoroutineContext().ensureActive()
            val socket =
                try {
                    server.accept()
                } catch (_: SocketTimeoutException) {
                    continue
                }
            when (val answer = socket.use { runCatching { answer(it, state) }.getOrDefault(Answer.Ignored) }) {
                is Answer.Code -> return answer.code
                Answer.Declined ->
                    throw ModelProviderException("The sign-in was cancelled.", kind = ModelErrorKind.Auth)
                Answer.Ignored -> Unit
            }
        }
    }

    private sealed interface Answer {
        class Code(val code: String) : Answer

        data object Declined : Answer

        data object Ignored : Answer
    }

    private fun answer(socket: Socket, state: String): Answer {
        socket.soTimeout = REQUEST_TIMEOUT_MS
        val target = requestTarget(socket.getInputStream())
        val query = target?.takeIf { it.substringBefore('?') == CALLBACK_PATH }?.let(::queryOf)
        val code = query?.get("code")
        return when {
            query == null -> {
                respond(socket, "404 Not Found", "Nothing here.")
                Answer.Ignored
            }
            // OpenRouter sends no state back when the person declines.
            code == null && "error" in query -> {
                respond(socket, "200 OK", "The sign-in was cancelled.")
                Answer.Declined
            }
            code.isNullOrEmpty() ||
                !MessageDigest.isEqual(query["state"].orEmpty().toByteArray(), state.toByteArray()) -> {
                respond(socket, "400 Bad Request", "This sign-in link isn't valid.")
                Answer.Ignored
            }
            else -> {
                respond(socket, "200 OK", "You're signed in.")
                Answer.Code(code)
            }
        }
    }

    /** The path and query of an HTTP GET's first line, or `null` for anything else. */
    private fun requestTarget(input: InputStream): String? {
        val head = StringBuilder()
        // Read through the blank line: closing with unread bytes resets the browser's connection.
        while (!head.endsWith("\r\n\r\n") && head.length < MAX_REQUEST_CHARS) {
            val byte = input.read()
            if (byte < 0) break
            head.append(byte.toChar())
        }
        val parts = head.lineSequence().firstOrNull().orEmpty().trim().split(' ')
        return parts.getOrNull(1)?.takeIf { parts[0] == "GET" && it.startsWith("/") }
    }

    private fun respond(socket: Socket, status: String, message: String) {
        val back = returnUrl
        val action =
            if (back == null) {
                "<p>You can go back to ${escape(appName)}.</p>"
            } else {
                "<p><a href=\"${escape(back)}\">Back to ${escape(appName)}</a></p>" +
                    // The button is there for browsers that don't let a page open an app by itself.
                    "<script>location.replace(document.querySelector('a').href)</script>"
            }
        val body =
            ("<!doctype html><html lang=\"en\"><meta charset=\"utf-8\">" +
                    "<meta name=\"viewport\" content=\"width=device-width\">" +
                    "<meta name=\"color-scheme\" content=\"light dark\">" +
                    "<title>${escape(appName)}</title>" +
                    "<style>body{font:18px system-ui;text-align:center;margin:30vh 24px 0}</style>" +
                    "<h1>${escape(message)}</h1>$action</html>")
                .toByteArray(Charsets.UTF_8)
        val headers =
            "HTTP/1.1 $status\r\n" +
                "Content-Type: text/html; charset=utf-8\r\n" +
                "Content-Length: ${body.size}\r\n" +
                "Cache-Control: no-store\r\n" +
                "Referrer-Policy: no-referrer\r\n" +
                "Connection: close\r\n\r\n"
        socket.getOutputStream().apply {
            write(headers.toByteArray(Charsets.US_ASCII))
            write(body)
            flush()
        }
    }

    private fun exchange(code: String, verifier: String): String {
        val request =
            JsonValue.Obj(
                    linkedMapOf(
                        "code" to JsonValue.Str(code),
                        "code_verifier" to JsonValue.Str(verifier),
                        "code_challenge_method" to JsonValue.Str("S256"),
                    )
                )
                .toJsonString()
        var connection: HttpURLConnection? = null
        try {
            connection =
                (URI(exchangeUrl).toURL().openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    doOutput = true
                    connectTimeout = EXCHANGE_TIMEOUT_MS
                    readTimeout = EXCHANGE_TIMEOUT_MS
                    setRequestProperty("Content-Type", "application/json")
                    setRequestProperty("Accept", "application/json")
                }
            connection.outputStream.use { it.write(request.toByteArray(Charsets.UTF_8)) }
            val status = connection.responseCode
            if (status !in 200..299) {
                throw ModelProviderException(
                    if (status >= 500) "OpenRouter had a problem (HTTP $status). Please try again."
                    else "OpenRouter didn't accept the sign-in. Please try again.",
                    httpStatus = status,
                    kind = if (status >= 500) ModelErrorKind.Server else ModelErrorKind.Auth,
                )
            }
            val body = connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val root = (JsonParser.parse(body) as? ParseResult.Success)?.value as? JsonValue.Obj
            return (root?.fields?.get("key") as? JsonValue.Str)?.value?.trim()?.takeIf { it.isNotEmpty() }
                ?: throw ModelProviderException("OpenRouter sent no key back. Please try again.")
        } catch (e: IOException) {
            throw ModelProviderException(
                "Couldn't reach OpenRouter. Check your connection and try again.",
                cause = e,
                kind = ModelErrorKind.Network,
            )
        } finally {
            connection?.disconnect()
        }
    }

    private companion object {
        const val LOOPBACK = "127.0.0.1"
        const val CALLBACK_PATH = "/callback"
        const val BACKLOG = 8
        const val ACCEPT_STEP_MS = 200
        const val REQUEST_TIMEOUT_MS = 5_000
        const val EXCHANGE_TIMEOUT_MS = 20_000
        const val MAX_REQUEST_CHARS = 16 * 1024

        val random = SecureRandom()

        fun randomToken(): String =
            Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32).also(random::nextBytes))

        fun challenge(verifier: String): String =
            Base64.getUrlEncoder()
                .withoutPadding()
                .encodeToString(
                    MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII))
                )

        fun encode(value: String): String = URLEncoder.encode(value, "UTF-8").replace("+", "%20")

        fun queryOf(target: String): Map<String, String> =
            target.substringAfter('?', "").split('&').filter { it.isNotEmpty() }.associate {
                URLDecoder.decode(it.substringBefore('='), "UTF-8") to
                    URLDecoder.decode(it.substringAfter('=', ""), "UTF-8")
            }

        fun escape(text: String): String =
            text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")
    }
}
