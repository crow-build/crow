package crow.agent

import com.sun.net.httpserver.HttpServer
import crow.schema.JsonParser
import crow.schema.JsonValue
import crow.schema.ParseResult
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.URI
import java.net.URLDecoder
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/** A sign-in end to end: a real loopback server, with this test as the browser and OpenRouter. */
class OpenRouterSignInTest {
    private val exchanged = AtomicReference<JsonValue.Obj?>(null)
    private var reply = 200 to """{"key":"sk-or-v1-test","user_id":"u"}"""
    private val openRouter =
        HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/keys") { http ->
                val body = http.requestBody.readBytes().decodeToString()
                exchanged.set((JsonParser.parse(body) as ParseResult.Success).value as JsonValue.Obj)
                val bytes = reply.second.toByteArray()
                http.sendResponseHeaders(reply.first, bytes.size.toLong())
                http.responseBody.use { it.write(bytes) }
            }
            start()
        }

    @AfterTest
    fun stop() {
        openRouter.stop(0)
    }

    private fun signIn(timeoutMillis: Long = 10_000L) =
        OpenRouterSignIn(
            appName = "Raven & co",
            returnUrl = "raven://connected",
            authorizeUrl = "https://openrouter.test/auth",
            exchangeUrl = "http://127.0.0.1:${openRouter.address.port}/keys",
            timeoutMillis = timeoutMillis,
        )

    private fun params(url: String): Map<String, String> =
        url.substringAfter('?').split('&').associate {
            it.substringBefore('=') to URLDecoder.decode(it.substringAfter('='), "UTF-8")
        }

    private fun get(url: String): Pair<Int, String> {
        val c = URI(url).toURL().openConnection() as HttpURLConnection
        val status = c.responseCode
        val body = (if (status < 400) c.inputStream else c.errorStream).use { it.readBytes().decodeToString() }
        return status to body
    }

    @Test
    fun theBrowserBringsTheCodeBackAndItBecomesAKey() = runBlocking {
        val page = AtomicReference<Pair<Int, String>>()
        val asked = AtomicReference<Map<String, String>>()
        val key =
            signIn().connect { url ->
                assertTrue(url.startsWith("https://openrouter.test/auth?"))
                val p = params(url)
                asked.set(p)
                thread { page.set(get("${p["callback_url"]}?code=one-time&state=${p["state"]}")) }
                true
            }
        assertEquals("sk-or-v1-test", key)
        assertEquals("Raven & co", asked.get()["key_label"])
        assertEquals("S256", asked.get()["code_challenge_method"])
        val sent = checkNotNull(exchanged.get()).fields
        assertEquals(JsonValue.Str("one-time"), sent["code"])
        // The verifier matches the challenge in the URL, and was never in the URL itself.
        val verifier = (sent["code_verifier"] as JsonValue.Str).value
        val hash = MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray())
        assertEquals(asked.get()["code_challenge"], Base64.getUrlEncoder().withoutPadding().encodeToString(hash))
        assertFalse(verifier in asked.get().values)
        while (page.get() == null) Thread.sleep(5)
        assertEquals(200, page.get().first)
        assertTrue("href=\"raven://connected\"" in page.get().second)
        assertTrue("Raven &amp; co" in page.get().second)
    }

    @Test
    fun aRequestWithoutThisSignInsStateIsTurnedAwayAndTheRealOneStillWorks() = runBlocking {
        val statuses = ArrayList<Int>()
        val key =
            signIn().connect { url ->
                val p = params(url)
                val callback = checkNotNull(p["callback_url"])
                thread {
                    statuses += get(callback.replace("/callback", "/favicon.ico")).first
                    statuses += get("$callback?code=stolen&state=guess").first
                    statuses += get("$callback?code=stolen").first
                    get("$callback?code=real&state=${p["state"]}")
                }
                true
            }
        assertEquals("sk-or-v1-test", key)
        assertEquals(listOf(404, 400, 400), statuses)
        assertEquals(JsonValue.Str("real"), checkNotNull(exchanged.get()).fields["code"])
    }

    @Test
    fun decliningNoBrowserATimeoutAndARefusedCodeEachSaySo() = runBlocking {
        val declined =
            assertFailsWith<ModelProviderException> {
                signIn().connect { url ->
                    thread { get("${params(url)["callback_url"]}?error=access_denied") }
                    true
                }
            }
        assertEquals("The sign-in was cancelled.", declined.message)

        val noBrowser = assertFailsWith<ModelProviderException> { signIn().connect { false } }
        assertTrue("No browser" in noBrowser.message.orEmpty())

        val late = assertFailsWith<ModelProviderException> { signIn(timeoutMillis = 100L).connect { true } }
        assertTrue("in time" in late.message.orEmpty())

        reply = 403 to """{"error":{"message":"Invalid code"}}"""
        val refused =
            assertFailsWith<ModelProviderException> {
                signIn().connect { url ->
                    val p = params(url)
                    thread { get("${p["callback_url"]}?code=used&state=${p["state"]}") }
                    true
                }
            }
        assertEquals(ModelErrorKind.Auth, refused.kind)
        assertEquals(403, refused.httpStatus)
    }

    @Test
    fun cancellingClosesTheServer() = runBlocking {
        val opened = CompletableDeferred<String>()
        val running = async(Dispatchers.IO) { signIn().connect { url -> opened.complete(url) } }
        val callback = checkNotNull(params(opened.await())["callback_url"])
        withTimeout(5_000L) { running.cancelAndJoin() }
        assertFailsWith<java.net.ConnectException> { get("$callback?code=x&state=y") }
        Unit
    }
}
